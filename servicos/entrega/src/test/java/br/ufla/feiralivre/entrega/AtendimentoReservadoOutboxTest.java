package br.ufla.feiralivre.entrega;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import br.ufla.feiralivre.TestData;
import br.ufla.feiralivre.entrega.service.EntregaService;
import br.ufla.feiralivre.mensageria.MensageriaConfig;

/**
 * O lado da Entrega no D6: reservar o atendimento passa a publicar
 * AtendimentoReservado, que é o evento que leva local, janela e data para a
 * projeção do núcleo. Sem ele, a tela de pedidos continuaria precisando de
 * uma segunda requisição a este serviço.
 */
@SpringBootTest
public class AtendimentoReservadoOutboxTest {

    @Autowired
    private EntregaService service;

    @Autowired
    private JdbcTemplate db;

    @Test
    public void reservarPublicaAtendimentoReservadoComOsDadosDaJanela() {
        Janela janela = janela(5);
        long pedido = TestData.id();

        service.reservarAtendimento(pedido, TestData.id(), janela.vendedor, janela.horarioId, janela.data);

        Map<String, Object> evento = db.queryForMap(
            "SELECT tipo, status, payload FROM outbox_evento WHERE agregado_id = ?", pedido);
        assertEquals("AtendimentoReservado", evento.get("tipo"));
        assertEquals("PENDENTE", evento.get("status"));
        String payload = String.valueOf(evento.get("payload"));
        assertTrue(payload.contains(janela.localNome), "o nome do local viaja no evento");
        assertTrue(payload.contains(janela.data));
        assertTrue(payload.contains("\"status\":\"ATIVA\""));
    }

    /**
     * Reserva e evento no mesmo commit: a janela cheia derruba a transação
     * inteira, e não pode sobrar um evento de uma reserva que não existe.
     */
    @Test
    public void reservaRecusadaNaoDeixaEvento() {
        Janela janela = janela(1);
        service.reservarAtendimento(TestData.id(), TestData.id(), janela.vendedor, janela.horarioId, janela.data);
        long segundoPedido = TestData.id();

        assertThrows(ResponseStatusException.class, () ->
            service.reservarAtendimento(segundoPedido, TestData.id(), janela.vendedor, janela.horarioId, janela.data));

        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_evento WHERE agregado_id = ?", Integer.class, segundoPedido));
    }

    @Test
    public void liberarPublicaAtendimentoLiberadoUmaVezSo() {
        Janela janela = janela(5);
        long pedido = TestData.id();
        service.reservarAtendimento(pedido, TestData.id(), janela.vendedor, janela.horarioId, janela.data);

        service.liberarAtendimento(pedido);
        service.liberarAtendimento(pedido);

        assertEquals(1, db.queryForObject(
            "SELECT COUNT(*) FROM outbox_evento WHERE agregado_id=? AND tipo='AtendimentoLiberado'", Integer.class, pedido),
            "a compensação da SAGA pode repetir, e a segunda vez não muda linha nenhuma");
    }

    @Test
    public void liberarPedidoSemReservaNaoPublicaEvento() {
        long pedido = TestData.id();

        service.liberarAtendimento(pedido);

        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM outbox_evento WHERE agregado_id=?", Integer.class, pedido));
    }

    /**
     * O outbox agora carrega três tipos. A chave de roteamento sai do tipo —
     * se ela voltasse a ser fixa no relê, um dos dois eventos seria publicado
     * na chave do outro e chegaria no consumidor errado, sem erro nenhum.
     */
    @Test
    public void cadaTipoDeEventoTemChaveDeRoteamentoPropria() {
        assertEquals("retirada.confirmada", MensageriaConfig.roteamento("RetiradaConfirmada"));
        assertEquals("atendimento.reservado", MensageriaConfig.roteamento("AtendimentoReservado"));
        assertEquals("atendimento.liberado", MensageriaConfig.roteamento("AtendimentoLiberado"));
        assertThrows(IllegalStateException.class, () -> MensageriaConfig.roteamento("TipoQueNinguemDeclarou"));
    }

    private record Janela(long vendedor, long horarioId, String data, String localNome) { }

    private Janela janela(int capacidade) {
        long vendedor = TestData.id();
        String nome = "Local do evento " + vendedor;
        long local = TestData.localRetirada(db, vendedor, nome);
        LocalDate data = EntregaService.hoje().plusDays(3);
        long horario = TestData.janela(db, local, data, capacidade, "08:00", "11:00");
        return new Janela(vendedor, horario, data.toString(), nome);
    }
}
