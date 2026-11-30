package br.ufla.feiralivre.resiliencia;

import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import br.ufla.feiralivre.ServicosSimulados;
import br.ufla.feiralivre.TestData;
import br.ufla.feiralivre.pedido.cliente.EntregaCliente;
import br.ufla.feiralivre.pedido.cliente.FalhaDoServico;
import br.ufla.feiralivre.pedido.cliente.ProducaoCliente;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * O D7: timeout, retry e circuit breaker nas chamadas do núcleo para Produção
 * e Entrega.
 *
 * <p>Cada teste aqui existe porque a configuração correspondente é <b>fácil de
 * escrever e difícil de conferir</b>: anotação que não vira aspecto, retry em
 * operação que não pode repetir, breaker que conta resposta de negócio como
 * falha. Nenhuma dessas três coisas aparece como erro — todas aparecem como
 * comportamento estranho em produção, meses depois.
 */
public class ResilienciaIntegrationTest extends ServicosSimulados {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProducaoCliente producao;

    @Autowired
    private EntregaCliente entrega;

    @Autowired
    private CircuitBreakerRegistry circuitos;

    @Autowired
    private JdbcTemplate db;

    /**
     * Os circuitos são beans de aplicação e guardam estado entre testes: sem
     * zerar, um teste que abre o circuito faz o próximo falhar por um motivo
     * que não tem nada a ver com o que ele afirma.
     */
    @BeforeEach
    public void fecharOsCircuitos() {
        circuitos.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    // ------------------------------------------------------------------
    // Retry: onde entra e, principalmente, onde NÃO entra
    // ------------------------------------------------------------------

    /**
     * Prova que o aspecto do retry está de fato ativo. Se a anotação não
     * virasse aspecto — por falta do {@code starter-aop}, por proxy não
     * aplicado, por engano de nome da instância — o número aqui seria 1, e
     * nenhum outro teste do projeto notaria.
     */
    @Test
    public void aLeituraDoProdutoEhRepetidaTresVezes() {
        long produto = TestData.id();
        produtoComFalhaDoServico(produto);

        assertThrows(FalhaDoServico.class, () -> producao.produto(produto));

        PRODUCAO.verify(3, getRequestedFor(urlEqualTo("/interno/produtos/" + produto)));
    }

    /**
     * <b>O teste mais importante deste arquivo.</b> A reserva de estoque não é
     * idempotente: {@code ProducaoService.reservar} grava uma linha nova em
     * {@code reserva_estoque} e baixa o lote a cada chamada. Se o retry
     * valesse para ela, um timeout — em que o serviço recebeu, executou, e só
     * a resposta se perdeu — reservaria o estoque DUAS ou TRÊS vezes, sem erro
     * em lugar nenhum e sem ninguém descobrir até faltar produto.
     */
    @Test
    public void aReservaDeEstoqueNaoEhRepetida() {
        reservaDeEstoqueComFalhaDoServico();

        assertThrows(FalhaDoServico.class, () -> producao.reservarEstoque(TestData.id(), TestData.id(), 1, "2030-01-01"));

        PRODUCAO.verify(1, postRequestedFor(urlEqualTo("/interno/reservas-estoque")));
    }

    /**
     * Mesmo motivo do anterior, com evidência diferente: o índice único
     * parcial {@code ux_reserva_atendimento_ativa} faz a segunda tentativa
     * violar restrição em vez de duplicar linha — e a SAGA leria esse erro
     * como falha e compensaria uma reserva que estava correta.
     */
    @Test
    public void aReservaDeAtendimentoNaoEhRepetida() {
        atendimentoComFalhaDoServico();

        assertThrows(FalhaDoServico.class, () -> entrega.reservarAtendimento(TestData.id(), 1, 1, 77, "2030-01-01"));

        ENTREGA.verify(1, postRequestedFor(urlEqualTo("/interno/atendimentos")));
    }

    /**
     * A compensação é a chamada que MAIS precisa de retry: ela roda quando
     * algo já deu errado, e desistir dela deixa estoque preso num pedido que
     * não existe. O ADR-0010 já exigia que ela fosse idempotente, e é isso que
     * torna o retry seguro aqui.
     */
    @Test
    public void aCompensacaoEhRepetidaPorqueEhIdempotente() {
        long pedido = TestData.id();
        devolucaoComFalhaDoServico();

        assertThrows(FalhaDoServico.class, () -> producao.devolverEstoque(pedido));

        PRODUCAO.verify(3, deleteRequestedFor(urlEqualTo("/interno/reservas-estoque/" + pedido)));
    }

    // ------------------------------------------------------------------
    // Circuit breaker
    // ------------------------------------------------------------------

    /**
     * <b>A configuração mais importante do D7.</b> "Estoque insuficiente" é um
     * 409: o serviço está vivo e a resposta é "não". Se isso contasse como
     * falha, uma feira cheia — em que muitos pedidos recebem recusa de negócio
     * — abriria o circuito e derrubaria a Produção para quem ainda tinha
     * estoque. O breaker ficaria aberto exatamente no dia de maior movimento.
     */
    @Test
    public void respostaDeNegocioNaoAbreOCircuito() {
        long vendedor = pessoa("vendedor.409");
        long comprador = pessoa("comprador.409");
        long produto = TestData.id();
        produtoExiste(produto, vendedor, "Alface (feira cheia)", 4.0);
        janelaDisponivel();
        estoqueInsuficiente();

        for (int i = 0; i < 12; i++)
            assertEquals(HttpStatus.CONFLICT, postPedido(produto, 1, 77L, "2030-01-01", comprador).getStatusCode());

        assertEquals(CircuitBreaker.State.CLOSED, circuito(ProducaoCliente.SERVICO).getState(),
            "doze recusas de negócio seguidas não podem abrir o circuito");
        assertEquals(0, circuito(ProducaoCliente.SERVICO).getMetrics().getNumberOfFailedCalls());
    }

    /**
     * O outro lado: falha de serviço abre o circuito, e o circuito aberto
     * <b>recusa sem sair pela rede</b>. A contagem de requisições no WireMock
     * parar de crescer é a prova de que o breaker está cortando a chamada, e
     * não só repassando o erro.
     */
    @Test
    public void falhasDeServicoAbremOCircuitoEEleRecusaSemChamar() {
        long produto = TestData.id();
        produtoComFalhaDoServico(produto);

        for (int i = 0; i < 3; i++)
            assertThrows(Exception.class, () -> producao.produto(produto));

        assertEquals(CircuitBreaker.State.OPEN, circuito(ProducaoCliente.SERVICO).getState());
        int chamadasAteAbrir = PRODUCAO.getAllServeEvents().size();

        assertThrows(CallNotPermittedException.class, () -> producao.produto(produto),
            "circuito aberto falha rápido, com exceção própria");

        assertEquals(chamadasAteAbrir, PRODUCAO.getAllServeEvents().size(),
            "a chamada recusada pelo circuito não chega à rede: é esse o ganho");
    }

    /**
     * Um circuito que abre e nunca fecha não é proteção, é indisponibilidade
     * permanente. Depois da espera ele vai para HALF_OPEN por conta própria
     * ({@code automatic-transition-from-open-to-half-open-enabled}) e as
     * chamadas de teste decidem se volta a fechar.
     */
    @Test
    public void oCircuitoAbertoVoltaAFecharQuandoOServicoSara() throws Exception {
        long produto = TestData.id();
        produtoComFalhaDoServico(produto);
        for (int i = 0; i < 3; i++) assertThrows(Exception.class, () -> producao.produto(produto));
        assertEquals(CircuitBreaker.State.OPEN, circuito(ProducaoCliente.SERVICO).getState());

        produtoExiste(produto, 1, "Produto que voltou", 2.0);
        Thread.sleep(1200); // BREAKER_ESPERA nos testes é 600ms

        // Nao se afirma HALF_OPEN aqui de proposito: o instante exato da
        // transicao depende do agendador do Resilience4j, e uma assercao de
        // estado intermediario viraria teste intermitente. O que importa e o
        // resultado -- as chamadas voltam a ser PERMITIDAS (se o circuito
        // ainda estivesse aberto, as duas linhas abaixo estourariam
        // CallNotPermittedException e o teste falharia alto) e o circuito
        // FECHA depois delas.
        producao.produto(produto);
        producao.produto(produto);

        assertEquals(CircuitBreaker.State.CLOSED, circuito(ProducaoCliente.SERVICO).getState(),
            "duas chamadas boas depois da espera fecham o circuito");
    }

    /** Os circuitos são por serviço: a Produção doente não derruba a Entrega. */
    @Test
    public void oCircuitoDeUmServicoNaoAfetaOOutro() {
        long produto = TestData.id();
        produtoComFalhaDoServico(produto);
        for (int i = 0; i < 3; i++) assertThrows(Exception.class, () -> producao.produto(produto));

        assertEquals(CircuitBreaker.State.OPEN, circuito(ProducaoCliente.SERVICO).getState());
        assertEquals(CircuitBreaker.State.CLOSED, circuito(EntregaCliente.SERVICO).getState());
    }

    // ------------------------------------------------------------------
    // Timeout
    // ------------------------------------------------------------------

    /**
     * Antes do D7 não havia timeout nenhum. Um serviço que aceita a conexão e
     * nunca responde prendia a thread do núcleo para sempre — e isso é pior
     * que um serviço caído: a thread presa não volta, o pool do Tomcat esvazia
     * e o núcleo para de responder inclusive nas rotas que não dependem de
     * ninguém. O timeout transforma "o sistema travou" em "um pedido falhou".
     */
    @Test
    public void respostaLentaEstouraOTimeoutEContaComoFalha() {
        long produto = TestData.id();
        produtoLento(produto, 1, 1500); // o timeout de leitura nos testes é 500ms

        long inicio = System.nanoTime();
        assertThrows(Exception.class, () -> producao.produto(produto));
        long decorridoMs = (System.nanoTime() - inicio) / 1_000_000L;

        assertTrue(decorridoMs < 3000, "desistiu antes de esperar as três respostas lentas inteiras: " + decorridoMs + "ms");
        assertNotEquals(0, circuito(ProducaoCliente.SERVICO).getMetrics().getNumberOfFailedCalls(),
            "timeout conta como falha de serviço: é o que faz o circuito poder abrir");
    }

    // ------------------------------------------------------------------
    // A rota de operação
    // ------------------------------------------------------------------

    /**
     * O estado dos circuitos é exposto pelo actuator. Não é enfeite: é como se
     * confere, no meio da demonstração do caos, se o circuito abriu de
     * verdade ou se só pareceu.
     */
    @Test
    public void oEstadoDosCircuitosEhVisivelPeloActuator() {
        ResponseEntity<Map> resposta = restTemplate.getForEntity("/actuator/circuitbreakers", Map.class);

        assertEquals(HttpStatus.OK, resposta.getStatusCode());
        assertTrue(resposta.getBody().toString().contains(ProducaoCliente.SERVICO));
        assertTrue(resposta.getBody().toString().contains(EntregaCliente.SERVICO));
    }

    /**
     * O breaker aberto aparece no health e NÃO pode derrubá-lo: o healthcheck
     * do Compose lê essa rota, e um 503 ali faria o Docker marcar como
     * unhealthy — e reiniciar — exatamente o container que estava se
     * protegendo de um vizinho doente.
     */
    @Test
    public void circuitoAbertoNaoDerrubaOHealthDoServico() {
        long produto = TestData.id();
        produtoComFalhaDoServico(produto);
        for (int i = 0; i < 3; i++) assertThrows(Exception.class, () -> producao.produto(produto));
        assertEquals(CircuitBreaker.State.OPEN, circuito(ProducaoCliente.SERVICO).getState());

        ResponseEntity<Map> saude = restTemplate.getForEntity("/actuator/health", Map.class);

        assertEquals(HttpStatus.OK, saude.getStatusCode(),
            "o container que se protege não pode ser reiniciado por isso");
        assertEquals("UP", saude.getBody().get("status"));
    }

    private CircuitBreaker circuito(String nome) {
        return circuitos.circuitBreaker(nome);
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
