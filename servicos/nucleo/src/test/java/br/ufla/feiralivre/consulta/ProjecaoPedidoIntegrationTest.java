package br.ufla.feiralivre.consulta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import br.ufla.feiralivre.TestData;
import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;

/**
 * O D6 do lado da LEITURA. Cada teste aqui alimenta a projeção só por evento,
 * nunca inserindo em {@code pedido}, {@code item_pedido} ou {@code fatura} —
 * e é isso que prova que o read model é derivado de eventos e não um SELECT
 * disfarçado: a projeção devolve pedidos que NÃO EXISTEM nas tabelas de
 * escrita deste mesmo banco.
 */
@SpringBootTest
public class ProjecaoPedidoIntegrationTest {

    @Autowired
    private ProjecaoPedidoService projecao;

    @Autowired
    private JdbcTemplate db;

    @Autowired
    private ObjectMapper json;

    @Test
    public void aProjecaoNasceDosEventosENaoDasTabelasDeEscrita() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();

        projecao.aceitar(pedidoCriado(pedido, comprador, "Alface crespa", 2, 9.0));
        projecao.aceitar(atendimentoReservado(pedido, "2030-05-10", "08:00", "11:00", "Feira do Centro"));

        Map<String, Object> linha = unico(comprador);
        assertEquals(pedido, ((Number) linha.get("id")).longValue());
        assertEquals("Alface crespa", linha.get("produtos"));
        assertEquals("Comprador de teste", linha.get("comprador_nome"));
        assertEquals(9.0, ((Number) linha.get("valor_total")).doubleValue(), 0.001);
        assertEquals("PENDENTE", linha.get("status"));
        assertEquals("PENDENTE", linha.get("fatura_status"));

        @SuppressWarnings("unchecked")
        Map<String, Object> retirada = (Map<String, Object>) linha.get("retirada");
        assertNotNull(retirada, "a janela de retirada vem do evento da Entrega, não de uma chamada HTTP");
        assertEquals("Feira do Centro", retirada.get("localNome"));
        assertEquals("2030-05-10", retirada.get("data"));
        assertEquals("08:00", retirada.get("horaInicio"));
        assertEquals("ATIVA", retirada.get("status"));

        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pedido WHERE id = ?", Integer.class, pedido),
            "nenhum teste deste arquivo escreve na tabela de escrita: a projeção é independente dela");
    }

    /**
     * O teste que mais importa deste desafio. Na SAGA do D5 a Entrega reserva
     * ANTES de o núcleo gravar o pedido, então AtendimentoReservado é
     * publicado antes de PedidoCriado — e o broker não promete ordem entre
     * chaves de roteamento diferentes. Se a projeção dependesse da ordem, a
     * janela de retirada sumiria da tela de forma intermitente, que é o pior
     * tipo de defeito: some em produção e não reproduz no teste.
     */
    @Test
    public void aOrdemDeChegadaDosEventosNaoAlteraAProjecao() throws Exception {
        long pedidoA = TestData.id();
        long compradorA = TestData.id();
        projecao.aceitar(pedidoCriado(pedidoA, compradorA, "Rúcula", 1, 5.0));
        projecao.aceitar(atendimentoReservado(pedidoA, "2030-06-01", "07:00", "10:00", "Praça"));

        long pedidoB = TestData.id();
        long compradorB = TestData.id();
        projecao.aceitar(atendimentoReservado(pedidoB, "2030-06-01", "07:00", "10:00", "Praça"));
        projecao.aceitar(pedidoCriado(pedidoB, compradorB, "Rúcula", 1, 5.0));

        assertEquals(semIdentificadores(unico(compradorA)), semIdentificadores(unico(compradorB)),
            "a mesma história em ordem invertida produz a mesma linha");
    }

    @Test
    public void eventoRepetidoEntraUmaVezSoENaoReaplica() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();
        String evento = pedidoCriado(pedido, comprador, "Cenoura", 3, 12.0);

        projecao.aceitar(evento);
        projecao.aceitar(evento);

        assertEquals(1, projecao.pedidosDoComprador(comprador).size());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM evento_recebido WHERE payload = ?", Integer.class, evento),
            "a duplicata é reconhecida pela chave única do evento_id");
    }

    /**
     * A SAGA compensada reservou atendimento e nunca criou o pedido. A linha
     * parcial existe na projeção (é o que torna a ordem irrelevante) e não
     * pode aparecer para ninguém.
     */
    @Test
    public void sagaCompensadaNaoVirouPedidoVisivel() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();

        projecao.aceitar(atendimentoReservado(pedido, "2030-07-07", "08:00", "12:00", "Mercado"));

        assertTrue(projecao.pedidosDoComprador(comprador).isEmpty());
        assertEquals(0, db.queryForObject("SELECT pedido_criado FROM pedido_consulta WHERE pedido_id = ?", Integer.class, pedido));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM evento_recebido WHERE payload LIKE ?", Integer.class, "%" + pedido + "%"),
            "o evento aconteceu de verdade e fica na fita, mesmo sem virar linha visível");
    }

    @Test
    public void retiradaConfirmadaMudaOStatusDaRetiradaNaProjecao() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();
        projecao.aceitar(pedidoCriado(pedido, comprador, "Beterraba", 1, 6.0));
        projecao.aceitar(atendimentoReservado(pedido, "2030-08-08", "09:00", "11:00", "Feira"));

        projecao.aceitar(evento("RetiradaConfirmada", Map.of("pedidoId", pedido)));

        @SuppressWarnings("unchecked")
        Map<String, Object> retirada = (Map<String, Object>) unico(comprador).get("retirada");
        assertEquals("RETIRADA", retirada.get("status"));
        assertEquals("Feira", retirada.get("localNome"), "o evento de retirada não apaga o que o outro evento trouxe");
    }

    /**
     * A tela desenha "vaga liberada" a partir deste status. Sem o evento, a
     * leitura diria ATIVA depois de um cancelamento — mostrando uma vaga que a
     * escrita já devolveu.
     */
    @Test
    public void atendimentoLiberadoMudaOStatusDaRetiradaNaProjecao() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();
        projecao.aceitar(pedidoCriado(pedido, comprador, "Abobrinha", 1, 4.0));
        projecao.aceitar(atendimentoReservado(pedido, "2030-10-10", "08:00", "10:00", "Quadra"));

        projecao.aceitar(evento("AtendimentoLiberado", Map.of("pedidoId", pedido, "status", "LIBERADA")));

        @SuppressWarnings("unchecked")
        Map<String, Object> retirada = (Map<String, Object>) unico(comprador).get("retirada");
        assertEquals("LIBERADA", retirada.get("status"));
        assertEquals("Quadra", retirada.get("localNome"), "liberar a vaga não apaga onde ela era");
    }

    @Test
    public void statusAlteradoAtualizaPedidoEFatura() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();
        projecao.aceitar(pedidoCriado(pedido, comprador, "Tomate", 2, 14.0));

        projecao.aceitar(evento("PedidoStatusAlterado", Map.of("pedidoId", pedido, "status", "CANCELADO", "faturaStatus", "CANCELADO")));

        Map<String, Object> linha = unico(comprador);
        assertEquals("CANCELADO", linha.get("status"));
        assertEquals("CANCELADO", linha.get("fatura_status"));
        assertEquals("Tomate", linha.get("produtos"), "o evento de status mexe só nas colunas dele");
    }

    /**
     * O replay do D6: a projeção é jogada fora e reconstruída da fita. O teste
     * simula a corrupção com um DELETE direto, porque é exatamente o estado em
     * que alguém chamaria o replay de verdade.
     */
    @Test
    public void replayReconstroiAProjecaoInteiraDaFita() throws Exception {
        long pedido = TestData.id();
        long comprador = TestData.id();
        projecao.aceitar(pedidoCriado(pedido, comprador, "Couve", 4, 16.0));
        projecao.aceitar(atendimentoReservado(pedido, "2030-09-09", "06:00", "09:00", "Galpão"));
        projecao.aceitar(evento("RetiradaConfirmada", Map.of("pedidoId", pedido)));
        Map<String, Object> antes = unico(comprador);

        db.update("DELETE FROM pedido_consulta");
        assertTrue(projecao.pedidosDoComprador(comprador).isEmpty(), "a projeção foi de fato destruída");

        Map<String, Object> resultado = projecao.reconstruir();

        assertEquals(antes, unico(comprador), "a linha reconstruída é igual à que os eventos produziram ao vivo");
        assertEquals(0, ((Number) resultado.get("eventosIgnorados")).intValue());
        assertTrue(((Number) resultado.get("eventosAplicados")).intValue() >= 3);
    }

    @Test
    public void replayNaoReescreveAFitaEPodeRodarDuasVezes() throws Exception {
        projecao.aceitar(pedidoCriado(TestData.id(), TestData.id(), "Salsinha", 1, 2.0));
        int fitaAntes = db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class);

        projecao.reconstruir();
        projecao.reconstruir();

        assertEquals(fitaAntes, db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class),
            "o replay só lê a fita; se escrevesse nela, a segunda reconstrução não teria o que reconstruir");
    }

    @Test
    public void eventoDeTipoDesconhecidoEntraNaFitaENaoTravaAFila() throws Exception {
        String eventoId = UUID.randomUUID().toString();
        String payload = json.writeValueAsString(Map.of(
            "eventoId", eventoId, "tipo", "AlgoQueNinguemImplementou",
            "ocorridoEm", Instant.now().toString(), "dados", Map.of("pedidoId", TestData.id())));

        projecao.aceitar(payload);

        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM evento_recebido WHERE evento_id = ?", Integer.class, eventoId),
            "registrar é o que permite dar ack e não entrar em laço de redentrega");
    }

    @Test
    public void payloadIlegivelNaoEntraNaFita() {
        int antes = db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class);

        projecao.aceitar("{isso nao e json");

        assertEquals(antes, db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class));
    }

    @Test
    public void eventoSemIdNaoEntraNaFita() throws Exception {
        int antes = db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class);

        projecao.aceitar(json.writeValueAsString(Map.of("tipo", "PedidoCriado", "dados", Map.of("pedidoId", 1))));

        assertEquals(antes, db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class),
            "sem id não há como reconhecer a duplicata depois: descartar é mais honesto que fingir idempotência");
    }

    private Map<String, Object> unico(long comprador) {
        List<Map<String, Object>> pedidos = projecao.pedidosDoComprador(comprador);
        assertEquals(1, pedidos.size(), "esperava exatamente um pedido projetado para este comprador");
        return pedidos.get(0);
    }

    /** Dois pedidos diferentes só podem ser comparados sem os ids e sem o relógio. */
    private static Map<String, Object> semIdentificadores(Map<String, Object> linha) {
        Map<String, Object> copia = new LinkedHashMap<>(linha);
        copia.remove("id");
        copia.remove("comprador_id");
        copia.remove("comprador_nome");
        copia.remove("fatura_id");
        copia.remove("data_pedido");
        copia.remove("projetado_em");
        copia.remove("retirada");
        @SuppressWarnings("unchecked")
        Map<String, Object> retirada = (Map<String, Object>) linha.get("retirada");
        if (retirada != null) {
            Map<String, Object> semPedido = new LinkedHashMap<>(retirada);
            semPedido.remove("pedidoId");
            copia.put("retirada", semPedido);
        }
        return copia;
    }

    private String pedidoCriado(long pedido, long comprador, String produto, int quantidade, double total) throws JsonProcessingException {
        Map<String, Object> dados = new LinkedHashMap<>();
        dados.put("pedidoId", pedido);
        dados.put("compradorId", comprador);
        dados.put("compradorNome", "Comprador de teste");
        dados.put("vendedorId", 1);
        dados.put("produtos", produto);
        dados.put("quantidade", quantidade);
        dados.put("valorTotal", total);
        dados.put("status", "PENDENTE");
        dados.put("dataPedido", "2026-11-29 12:00:00");
        dados.put("faturaId", pedido);
        dados.put("faturaValor", total);
        dados.put("faturaStatus", "PENDENTE");
        return evento("PedidoCriado", dados);
    }

    private String atendimentoReservado(long pedido, String data, String inicio, String fim, String local) throws JsonProcessingException {
        Map<String, Object> dados = new LinkedHashMap<>();
        dados.put("pedidoId", pedido);
        dados.put("status", "ATIVA");
        dados.put("data", data);
        dados.put("horaInicio", inicio);
        dados.put("horaFim", fim);
        dados.put("localNome", local);
        dados.put("localEndereco", "Rua de teste, 100");
        return evento("AtendimentoReservado", dados);
    }

    private String evento(String tipo, Map<String, Object> dados) throws JsonProcessingException {
        Map<String, Object> evento = new LinkedHashMap<>();
        evento.put("eventoId", UUID.randomUUID().toString());
        evento.put("tipo", tipo);
        evento.put("ocorridoEm", Instant.now().toString());
        evento.put("dados", dados);
        return json.writeValueAsString(evento);
    }
}
