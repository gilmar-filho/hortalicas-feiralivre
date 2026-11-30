package br.ufla.feiralivre.resiliencia;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import br.ufla.feiralivre.ServicosSimulados;
import br.ufla.feiralivre.TestData;
import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;
import br.ufla.feiralivre.observabilidade.Correlacao;
import br.ufla.feiralivre.observabilidade.CorrelacaoFiltro;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * O rastreio ponta a ponta do D7. A rubrica da disciplina pede
 * "correlation-id em todo log", e este arquivo verifica isso <b>lendo os
 * próprios eventos de log</b>, não só conferindo cabeçalhos: um id que chega
 * na requisição e não aparece na linha de log não serviu para nada.
 *
 * <p>O caminho coberto é o inteiro: cabeçalho HTTP de entrada → cabeçalho
 * propagado para Produção e Entrega → campo dentro do evento no outbox → MDC
 * restaurado no consumidor da projeção.
 */
public class CorrelacaoIntegrationTest extends ServicosSimulados {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ProjecaoPedidoService projecao;

    @Autowired
    private JdbcTemplate db;

    @Autowired
    private ObjectMapper json;

    private ListAppender<ILoggingEvent> linhasDeLog;
    private Logger logger;
    private ListAppender<ILoggingEvent> linhasDoFiltro;
    private Logger loggerDoFiltro;

    @BeforeEach
    public void escutarOLog() {
        linhasDeLog = new ListAppender<>();
        linhasDeLog.start();
        logger = (Logger) LoggerFactory.getLogger(ProjecaoPedidoService.class);
        logger.addAppender(linhasDeLog);

        linhasDoFiltro = new ListAppender<>();
        linhasDoFiltro.start();
        loggerDoFiltro = (Logger) LoggerFactory.getLogger(CorrelacaoFiltro.class);
        loggerDoFiltro.addAppender(linhasDoFiltro);
    }

    @AfterEach
    public void pararDeEscutar() {
        if (logger != null) logger.detachAppender(linhasDeLog);
        if (loggerDoFiltro != null) loggerDoFiltro.detachAppender(linhasDoFiltro);
    }

    @Test
    public void oIdRecebidoAtravessaAsFronteirasHttpEVoltaNaResposta() {
        long vendedor = pessoa("vendedor.rastro");
        long comprador = pessoa("comprador.rastro");
        long produto = TestData.id();
        servicosAceitamPedido(produto, vendedor, "Alface (rastro)", 3.0);
        String id = "rastro-" + System.nanoTime();

        ResponseEntity<Map> resposta = postPedido(produto, 1, comprador, id);

        assertEquals(HttpStatus.OK, resposta.getStatusCode());
        assertEquals(id, resposta.getHeaders().getFirst(Correlacao.CABECALHO),
            "o id volta na resposta: é como quem chamou sabe o que procurar no log");
        PRODUCAO.verify(getRequestedFor(urlEqualTo("/interno/produtos/" + produto))
            .withHeader(Correlacao.CABECALHO, equalTo(id)));
        ENTREGA.verify(getRequestedFor(urlPathEqualTo("/interno/atendimentos/disponibilidade"))
            .withHeader(Correlacao.CABECALHO, equalTo(id)));
        PRODUCAO.verify(postRequestedFor(urlEqualTo("/interno/reservas-estoque"))
            .withHeader(Correlacao.CABECALHO, equalTo(id)));
        ENTREGA.verify(postRequestedFor(urlEqualTo("/interno/atendimentos"))
            .withHeader(Correlacao.CABECALHO, equalTo(id)));
    }

    @Test
    public void requisicaoSemCabecalhoGanhaUmIdProprio() {
        ResponseEntity<List> resposta = restTemplate.getForEntity("/api/pedidos?compradorId=1", List.class);

        String id = resposta.getHeaders().getFirst(Correlacao.CABECALHO);
        assertNotNull(id, "nenhuma requisição fica sem id: senão o log dela é inútil");
        assertEquals(36, id.length(), "um uuid, quando o chamador não trouxe nada");
    }

    /**
     * <b>O teste que justifica o desenho.</b> O rastro precisa sobreviver ao
     * outbox: entre o POST e a projeção existem um commit, um relê agendado e
     * um broker, e nesse caminho não há thread nem requisição de onde um
     * mecanismo automático pudesse propagar contexto. O id dentro do payload é
     * o único que atravessa.
     */
    @Test
    public void oIdEntraNoPayloadDoEventoEAtravessaOOutbox() {
        long vendedor = pessoa("vendedor.outbox.rastro");
        long comprador = pessoa("comprador.outbox.rastro");
        long produto = TestData.id();
        servicosAceitamPedido(produto, vendedor, "Couve (rastro)", 2.0);
        String id = "rastro-outbox-" + System.nanoTime();

        long pedido = ((Number) postPedido(produto, 1, comprador, id).getBody().get("id")).longValue();

        String payload = db.queryForObject(
            "SELECT payload FROM outbox_evento WHERE agregado_id = ? AND tipo = 'PedidoCriado'", String.class, pedido);
        assertTrue(payload.contains("\"" + Correlacao.CAMPO_NO_EVENTO + "\":\"" + id + "\""),
            "o id da requisição viaja dentro do evento: " + payload);
    }

    /**
     * E do outro lado da travessia: o consumidor restaura o id no MDC, então a
     * linha de log da projeção aponta de volta para o POST que começou tudo.
     * Este é o "correlation-id em todo log" da rubrica, verificado no evento
     * de log e não no cabeçalho.
     */
    @Test
    public void aProjecaoLogaComOIdQueVeioNoEvento() throws Exception {
        String id = "rastro-projecao-" + System.nanoTime();

        projecao.aceitar(eventoComCorrelacao(id, TestData.id(), TestData.id()));

        ILoggingEvent linha = linhaComMensagem("aplicado");
        assertNotNull(linha, "a projeção precisa logar o que aplicou");
        assertEquals(id, linha.getMDCPropertyMap().get(Correlacao.CHAVE),
            "a linha de log da projeção carrega o id da requisição original");
    }

    /**
     * A thread do consumidor vem de um pool e vive muito. Sem limpar o MDC, o
     * próximo evento herdaria o id do anterior — e o log passaria a mentir de
     * um jeito que ninguém desconfia, porque continua havendo um id lá.
     */
    @Test
    public void aThreadDoConsumidorNaoGuardaOIdDoEventoAnterior() throws Exception {
        projecao.aceitar(eventoComCorrelacao("rastro-primeiro-" + System.nanoTime(), TestData.id(), TestData.id()));

        assertNull(Correlacao.atual(), "o id do evento anterior não pode sobrar na thread");
    }

    /**
     * O id vem de fora e vai para dentro de linhas de log. Um valor com quebra
     * de linha deixaria quem chama inventar uma linha de log inteira — e um
     * log em que não se confia é pior que nenhum log.
     */
    @Test
    public void idComQuebraDeLinhaEhSaneado() {
        HttpHeaders cabecalhos = new HttpHeaders();
        cabecalhos.set(Correlacao.CABECALHO, "bom-prefixo");

        ResponseEntity<List> resposta = restTemplate.exchange(
            "/api/pedidos?compradorId=1", org.springframework.http.HttpMethod.GET,
            new HttpEntity<>(cabecalhos), List.class);

        String devolvido = resposta.getHeaders().getFirst(Correlacao.CABECALHO);
        assertEquals("bom-prefixo", devolvido);
        assertFalse(devolvido.contains("\n"));
        assertEquals("abcDEF123_.-", Correlacao.definir("abc DEF/123\n_.-#"),
            "só sobram caracteres seguros para uma linha de log");
        Correlacao.limpar();
    }

    /**
     * <b>O defeito que rodar o roteiro do caos encontrou.</b> O rastreio
     * existia e não era demonstrável: Produção e Entrega recebiam o id no
     * cabeçalho, punham no MDC e não escreviam log nenhum no caminho do
     * pedido — então o C5 do roteiro procurava o id no log dos dois e não
     * achava nada. Um rastro que não se acha é igual a não ter rastro.
     *
     * <p>A ordem dentro do {@code finally} também está presa aqui: a linha
     * sai <b>antes</b> de {@code Correlacao.limpar()}. Invertido, ela sai sem
     * o id — justamente a linha que existe para carregá-lo, e sem erro nenhum
     * que denuncie.
     */
    @Test
    public void todaRequisicaoDeixaUmaLinhaDeLogComOId() {
        String id = "rastro-filtro-" + System.nanoTime();
        HttpHeaders cabecalhos = new HttpHeaders();
        cabecalhos.set(Correlacao.CABECALHO, id);

        restTemplate.exchange("/api/pedidos?compradorId=1", org.springframework.http.HttpMethod.GET,
            new HttpEntity<>(cabecalhos), List.class);

        ILoggingEvent linha = linhasDoFiltro.list.stream()
            .filter(l -> id.equals(l.getMDCPropertyMap().get(Correlacao.CHAVE)))
            .findFirst().orElse(null);
        assertNotNull(linha, "a requisição precisa deixar uma linha de log com o id");
        assertTrue(linha.getFormattedMessage().contains("GET /api/pedidos"),
            "a linha diz o método e o caminho: " + linha.getFormattedMessage());
        assertFalse(linha.getFormattedMessage().contains("compradorId"),
            "a query string fica fora do log de propósito: é onde dado de quem usa aparece sem ninguém decidir");
    }

    /**
     * O healthcheck do Compose bate no {@code /actuator/health} a cada poucos
     * segundos. Uma linha por batida afogaria o rastro que o C5 existe para
     * mostrar, então o actuator fica fora do log de acesso — e o MDC continua
     * valendo para qualquer linha que o próprio actuator gere.
     */
    @Test
    public void oActuatorNaoEntraNoLogDeAcesso() {
        restTemplate.getForEntity("/actuator/health", Map.class);

        assertTrue(linhasDoFiltro.list.stream().noneMatch(l -> l.getFormattedMessage().contains("/actuator")),
            "o healthcheck não pode virar ruído no log");
    }

    private ILoggingEvent linhaComMensagem(String trecho) {
        List<ILoggingEvent> linhas = linhasDeLog.list;
        return linhas.stream().filter(l -> l.getFormattedMessage().contains(trecho)).findFirst().orElse(null);
    }

    private String eventoComCorrelacao(String correlacao, long pedido, long comprador) throws JsonProcessingException {
        Map<String, Object> dados = new LinkedHashMap<>();
        dados.put("pedidoId", pedido);
        dados.put("compradorId", comprador);
        dados.put("compradorNome", "Comprador do rastro");
        dados.put("vendedorId", 1);
        dados.put("produtos", "Produto do rastro");
        dados.put("quantidade", 1);
        dados.put("valorTotal", 1.0);
        dados.put("status", "PENDENTE");
        dados.put("faturaStatus", "PENDENTE");
        Map<String, Object> evento = new LinkedHashMap<>();
        evento.put("eventoId", UUID.randomUUID().toString());
        evento.put("tipo", "PedidoCriado");
        evento.put("ocorridoEm", Instant.now().toString());
        evento.put(Correlacao.CAMPO_NO_EVENTO, correlacao);
        evento.put("dados", dados);
        return json.writeValueAsString(evento);
    }

    private long pessoa(String prefixo) {
        return TestData.usuario(db, prefixo, TestData.email(prefixo), "123456");
    }

    private ResponseEntity<Map> postPedido(long produto, int quantidade, long comprador, String correlacao) {
        Map<String, Object> corpo = new HashMap<>();
        corpo.put("produtoId", produto);
        corpo.put("quantidade", quantidade);
        corpo.put("horarioRetiradaId", 77L);
        corpo.put("dataRetirada", TestData.hoje().plusDays(2).toString());
        corpo.put("compradorId", comprador);
        HttpHeaders cabecalhos = new HttpHeaders();
        cabecalhos.set(Correlacao.CABECALHO, correlacao);
        cabecalhos.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity("/api/pedidos", new HttpEntity<>(corpo, cabecalhos), Map.class);
    }
}
