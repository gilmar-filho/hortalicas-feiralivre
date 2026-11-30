package br.ufla.feiralivre.consulta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import br.ufla.feiralivre.ServicosSimulados;
import br.ufla.feiralivre.TestData;
import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;
import br.ufla.feiralivre.pedido.service.PedidoService;

/**
 * O D6 do lado da ESCRITA: o pedido e o evento que vai alimentar a projeção
 * nascem no mesmo commit. O teste da ponta a ponta local — outbox do núcleo
 * alimentando a projeção do núcleo — fecha o ciclo sem precisar de broker.
 */
public class PedidoOutboxIntegrationTest extends ServicosSimulados {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProjecaoPedidoService projecao;

    @Autowired
    private PedidoService pedidoService;

    @Autowired
    private JdbcTemplate db;

    @Test
    public void criarPedidoGravaPedidoCriadoNoOutboxDoMesmoCommit() {
        long vendedor = pessoa("vendedor.outbox");
        long comprador = pessoa("comprador.outbox");
        long produto = TestData.id();
        servicosAceitamPedido(produto, vendedor, "Alface (outbox)", 4.50);

        long pedido = criarPedido(produto, 2, comprador);

        Map<String, Object> evento = db.queryForMap(
            "SELECT tipo, status, agregado_id, payload FROM outbox_evento WHERE agregado_id = ?", pedido);
        assertEquals("PedidoCriado", evento.get("tipo"));
        assertEquals("PENDENTE", evento.get("status"), "quem publica é o relê, depois do commit");
        String payload = String.valueOf(evento.get("payload"));
        assertTrue(payload.contains("Alface (outbox)"), "o nome do produto viaja no evento: a projeção não pode buscá-lo na Produção");
        assertTrue(payload.contains("comprador.outbox"), "o nome do comprador também, pelo mesmo motivo");
        assertTrue(payload.contains("\"faturaStatus\":\"PENDENTE\""));
    }

    /**
     * Se o evento fosse gravado antes das reservas, ou fora da transação, uma
     * SAGA compensada deixaria na fila um PedidoCriado de um pedido que nunca
     * existiu — e a projeção mostraria um pedido fantasma para o comprador.
     */
    @Test
    public void sagaCompensadaNaoDeixaEventoNoOutbox() {
        long vendedor = pessoa("vendedor.compensado");
        long comprador = pessoa("comprador.compensado");
        long produto = TestData.id();
        produtoExiste(produto, vendedor, "Rúcula (compensada)", 3.00);
        janelaDisponivel();
        estoqueReservado();
        atendimentoRecusado(409, "Janela de retirada cheia");
        devolucoesAceitas();

        ResponseEntity<Map> resposta = postPedido(produto, 1, 77L, TestData.hoje().plusDays(2).toString(), comprador);

        assertEquals(HttpStatus.CONFLICT, resposta.getStatusCode());
        // O id foi reservado e queimado antes das chamadas remotas (ver a nota
        // em PedidoService.criar): é por ele que se procura o evento fantasma,
        // e não por "outbox vazio" — a suíte compartilha o banco.
        long idQueimado = db.queryForObject("SELECT valor FROM pedido_sequencia WHERE id = 1", Long.class);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_evento WHERE agregado_id = ?", Integer.class, idQueimado),
            "a SAGA compensou: não existe pedido, logo não pode existir evento de pedido criado");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pedido WHERE id = ?", Integer.class, idQueimado));
    }

    @Test
    public void cancelarPedidoGravaPedidoStatusAlteradoNoOutbox() {
        long vendedor = pessoa("vendedor.cancelamento");
        long comprador = pessoa("comprador.cancelamento");
        long produto = TestData.id();
        servicosAceitamPedido(produto, vendedor, "Couve (cancelada)", 5.00);
        long pedido = criarPedido(produto, 1, comprador);

        // Direto no serviço, como os outros testes de status: o PATCH por HTTP
        // não é suportado pela fábrica de requisições padrão do TestRestTemplate.
        pedidoService.atualizarStatus(pedido, "CANCELADO", vendedor);

        List<Map<String, Object>> eventos = db.queryForList(
            "SELECT tipo, payload FROM outbox_evento WHERE agregado_id = ? ORDER BY id", pedido);
        assertEquals(2, eventos.size(), "criar e cancelar são dois eventos do mesmo agregado");
        assertEquals("PedidoStatusAlterado", eventos.get(1).get("tipo"));
        assertTrue(String.valueOf(eventos.get(1).get("payload")).contains("CANCELADO"));
    }

    /**
     * O ciclo fechado: o evento que a escrita gravou, entregue à projeção, faz
     * a linha de leitura bater com a linha de escrita. Sem isto os dois lados
     * poderiam estar certos cada um no seu teste e discordar no sistema.
     */
    @Test
    public void oEventoGravadoPelaEscritaAlimentaAProjecaoComOMesmoPedido() {
        long vendedor = pessoa("vendedor.ciclo");
        long comprador = pessoa("comprador.ciclo");
        long produto = TestData.id();
        servicosAceitamPedido(produto, vendedor, "Cenoura (ciclo)", 7.00);
        long pedido = criarPedido(produto, 3, comprador);

        projecao.aceitar(db.queryForObject(
            "SELECT payload FROM outbox_evento WHERE agregado_id = ? AND tipo = 'PedidoCriado'", String.class, pedido));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> doLadoDeEscrita = restTemplate.getForObject("/api/pedidos?compradorId=" + comprador, List.class);
        assertEquals(1, doLadoDeEscrita.size());
        Map<String, Object> escrita = doLadoDeEscrita.get(0);
        List<Map<String, Object>> leitura = projecao.pedidosDoComprador(comprador);
        assertEquals(1, leitura.size());
        Map<String, Object> projetado = leitura.get(0);

        assertEquals(escrita.get("id"), projetado.get("id"));
        assertEquals(escrita.get("status"), projetado.get("status"));
        assertEquals(escrita.get("produtos"), projetado.get("produtos"));
        assertEquals(escrita.get("comprador_nome"), projetado.get("comprador_nome"));
        assertEquals(escrita.get("fatura_status"), projetado.get("fatura_status"));
        assertEquals(((Number) escrita.get("valor_total")).doubleValue(),
            ((Number) projetado.get("valor_total")).doubleValue(), 0.001);
        assertNotNull(projetado.get("projetado_em"));
    }

    private long criarPedido(long produto, int quantidade, long comprador) {
        LocalDate data = TestData.hoje().plusDays(2);
        ResponseEntity<Map> resposta = postPedido(produto, quantidade, 77L, data.toString(), comprador);
        assertEquals(HttpStatus.OK, resposta.getStatusCode());
        return ((Number) resposta.getBody().get("id")).longValue();
    }

    private long pessoa(String prefixo) {
        return TestData.usuario(db, prefixo, TestData.email(prefixo), "123456");
    }

    private ResponseEntity<Map> postPedido(long produto, int quantidade, Long horario, String data, long comprador) {
        Map<String, Object> request = new HashMap<>();
        request.put("produtoId", produto);
        request.put("quantidade", quantidade);
        request.put("horarioRetiradaId", horario);
        request.put("dataRetirada", data);
        request.put("compradorId", comprador);
        return restTemplate.postForEntity("/api/pedidos", request, Map.class);
    }
}
