package br.ufla.feiralivre.consulta.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import br.ufla.feiralivre.consulta.repository.ConsultaRepository;
import br.ufla.feiralivre.observabilidade.Correlacao;

/**
 * A projeção do D6: o read model dos pedidos, alimentado SÓ por evento.
 *
 * <p>Nenhum método aqui lê as tabelas de escrita ({@code pedido}, {@code
 * item_pedido}, {@code fatura}) nem chama Produção ou Entrega por HTTP. É
 * essa restrição que faz do read model um read model: se ele pudesse
 * consultar a origem, seria cache, e um teste que apagasse a projeção
 * continuaria passando.
 *
 * <p>Antes do D6, a tela "Meus pedidos" era montada com DUAS requisições e um
 * join no navegador ({@code comRetirada} no frontend): a lista vinha do
 * núcleo e a janela de retirada vinha da Entrega. Agora é uma consulta a uma
 * tabela só, no banco do núcleo, e o preço é consistência eventual.
 */
@Service
public class ProjecaoPedidoService {
    private static final Logger log = LoggerFactory.getLogger(ProjecaoPedidoService.class);

    public static final String PEDIDO_CRIADO = "PedidoCriado";
    public static final String PEDIDO_STATUS_ALTERADO = "PedidoStatusAlterado";
    public static final String ATENDIMENTO_RESERVADO = "AtendimentoReservado";
    public static final String ATENDIMENTO_LIBERADO = "AtendimentoLiberado";
    public static final String RETIRADA_CONFIRMADA = "RetiradaConfirmada";

    private final ConsultaRepository repository;
    private final ObjectMapper json;

    public ProjecaoPedidoService(ConsultaRepository repository, ObjectMapper json) {
        this.repository = repository;
        this.json = json;
    }

    /**
     * Ponto de entrada do consumidor. Grava o evento na fita e aplica o
     * efeito na MESMA transação: duplicata entra pela chave única e não
     * reaplica; falha no efeito desfaz o registro e a mensagem volta.
     */
    @Transactional
    public void aceitar(String payload) {
        JsonNode evento;
        try {
            evento = json.readTree(payload);
        } catch (JsonProcessingException e) {
            log.error("Projeção: evento ilegível descartado (não há como reprocessá-lo): {}", payload);
            return;
        }
        // D7: o rastreio atravessa o broker. O id de correlação vem DENTRO do
        // evento, não num cabeçalho de mensagem, porque entre a requisição que
        // o originou e esta linha existe um outbox e um relê agendado — e ali
        // não há mais thread nem requisição de onde propagar contexto. Com o
        // id restaurado no MDC, toda linha de log daqui para baixo volta a
        // apontar para o POST que começou tudo.
        String correlacao = evento.path(Correlacao.CAMPO_NO_EVENTO).asText(null);
        if (correlacao != null) Correlacao.definir(correlacao);
        try {
            registrarEAplicar(payload, evento);
        } finally {
            // A thread do consumidor é de um pool e vive muito: sem limpar, o
            // próximo evento herdaria o id deste e o log mentiria em silêncio.
            if (correlacao != null) Correlacao.limpar();
        }
    }

    private void registrarEAplicar(String payload, JsonNode evento) {
        String eventoId = evento.path("eventoId").asText();
        String tipo = evento.path("tipo").asText();
        if (eventoId.isEmpty() || tipo.isEmpty()) {
            log.error("Projeção: evento sem eventoId ou sem tipo descartado: {}", payload);
            return;
        }
        if (repository.registrar(eventoId, tipo, payload) == 0) {
            log.info("Projeção: evento {} já estava na fita; duplicata descartada", eventoId);
            return;
        }
        log.info("Projeção: evento {} do tipo {} aplicado", eventoId, tipo);
        aplicar(tipo, evento);
    }

    /**
     * Reconstrói a projeção do zero relendo a fita na ordem de chegada. É o
     * replay do D6, e ele existe por dois motivos práticos: projeção corrompida
     * ou coluna nova não precisam de migração de dados, e a fita passa a ser a
     * única fonte de verdade da LEITURA.
     *
     * <p>O replay NÃO reescreve a fita: ele só aplica efeitos. Por isso usa
     * {@code aplicar} direto, pulando o {@code registrar} — senão a segunda
     * reconstrução não teria nada a reconstruir.
     */
    @Transactional
    public Map<String, Object> reconstruir() {
        repository.esvaziarProjecao();
        List<Map<String, Object>> fita = repository.fita();
        int aplicados = 0;
        int ignorados = 0;
        for (Map<String, Object> linha : fita) {
            String tipo = String.valueOf(linha.get("tipo"));
            try {
                aplicar(tipo, json.readTree(String.valueOf(linha.get("payload"))));
                aplicados++;
            } catch (JsonProcessingException e) {
                log.error("Replay: evento {} da fita é ilegível e foi pulado", linha.get("evento_id"));
                ignorados++;
            }
        }
        Map<String, Object> resultado = new LinkedHashMap<>();
        resultado.put("eventosNaFita", fita.size());
        resultado.put("eventosAplicados", aplicados);
        resultado.put("eventosIgnorados", ignorados);
        resultado.put("pedidosVisiveis", repository.linhasVisiveis());
        log.info("Replay concluído: {} eventos na fita, {} aplicados, {} pedidos visíveis",
            fita.size(), aplicados, resultado.get("pedidosVisiveis"));
        return resultado;
    }

    private void aplicar(String tipo, JsonNode evento) {
        JsonNode dados = evento.path("dados");
        long pedidoId = dados.path("pedidoId").asLong();
        switch (tipo) {
            case PEDIDO_CRIADO -> repository.aplicarPedidoCriado(
                pedidoId,
                dados.path("compradorId").asLong(),
                dados.path("compradorNome").asText(null),
                dados.path("vendedorId").asLong(),
                dados.path("produtos").asText(null),
                dados.path("quantidade").asInt(),
                dados.path("valorTotal").asDouble(),
                dados.path("status").asText(null),
                dados.path("dataPedido").asText(null),
                dados.path("faturaId").isMissingNode() ? null : dados.path("faturaId").asLong(),
                dados.path("faturaValor").isMissingNode() ? null : dados.path("faturaValor").asDouble(),
                dados.path("faturaStatus").asText(null));
            case PEDIDO_STATUS_ALTERADO -> repository.aplicarStatusAlterado(
                pedidoId, dados.path("status").asText(null), dados.path("faturaStatus").asText(null));
            case ATENDIMENTO_RESERVADO -> repository.aplicarAtendimentoReservado(
                pedidoId,
                dados.path("status").asText(null),
                dados.path("data").asText(null),
                dados.path("horaInicio").asText(null),
                dados.path("horaFim").asText(null),
                dados.path("localNome").asText(null),
                dados.path("localEndereco").asText(null));
            case ATENDIMENTO_LIBERADO -> repository.aplicarStatusDaRetirada(pedidoId, "LIBERADA");
            case RETIRADA_CONFIRMADA -> repository.aplicarStatusDaRetirada(pedidoId, "RETIRADA");
            // Registrado na fita e não aplicado: o ack impede a redentrega em
            // laço, e o aviso diz que existe produtor publicando numa chave
            // que esta projeção escuta e não entende.
            default -> log.warn("Projeção: tipo de evento desconhecido na fila, registrado e não aplicado: {}", tipo);
        }
    }

    /**
     * Monta a resposta no formato que a tela já consome, com a retirada como
     * objeto aninhado — exatamente o que o {@code comRetirada} do frontend
     * montava com a segunda requisição.
     */
    public List<Map<String, Object>> pedidosDoComprador(long compradorId) {
        List<Map<String, Object>> resposta = new ArrayList<>();
        for (Map<String, Object> linha : repository.pedidosDoComprador(compradorId)) {
            Map<String, Object> pedido = new LinkedHashMap<>();
            pedido.put("id", linha.get("pedido_id"));
            pedido.put("comprador_id", linha.get("comprador_id"));
            pedido.put("comprador_nome", linha.get("comprador_nome"));
            pedido.put("vendedor_id", linha.get("vendedor_id"));
            pedido.put("produtos", linha.get("produtos"));
            pedido.put("quantidade", linha.get("quantidade"));
            pedido.put("valor_total", linha.get("valor_total"));
            pedido.put("status", linha.get("status"));
            pedido.put("data_pedido", linha.get("data_pedido"));
            pedido.put("fatura_id", linha.get("fatura_id"));
            pedido.put("fatura_valor", linha.get("fatura_valor"));
            pedido.put("fatura_status", linha.get("fatura_status"));
            pedido.put("retirada", retirada(linha));
            pedido.put("projetado_em", linha.get("atualizado_em"));
            resposta.add(pedido);
        }
        return resposta;
    }

    /**
     * {@code null} quando o AtendimentoReservado ainda não chegou. A tela já
     * sabe desenhar isso — ela desenhava quando a segunda requisição falhava.
     */
    private static Map<String, Object> retirada(Map<String, Object> linha) {
        if (linha.get("retirada_data") == null && linha.get("retirada_status") == null) return null;
        Map<String, Object> retirada = new LinkedHashMap<>();
        retirada.put("pedidoId", linha.get("pedido_id"));
        retirada.put("status", linha.get("retirada_status"));
        retirada.put("data", linha.get("retirada_data"));
        retirada.put("horaInicio", linha.get("retirada_hora_inicio"));
        retirada.put("horaFim", linha.get("retirada_hora_fim"));
        retirada.put("localNome", linha.get("retirada_local_nome"));
        retirada.put("localEndereco", linha.get("retirada_local_endereco"));
        return retirada;
    }
}
