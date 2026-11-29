package br.ufla.feiralivre.pedido.cliente;

import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;

/**
 * Cliente da Entrega, pela mesma regra do {@link ProducaoCliente}: breaker em
 * tudo, retry só no que é idempotente.
 *
 * <p>Aqui a prova de que {@link #reservarAtendimento} não pode repetir está no
 * próprio schema — {@code ux_reserva_atendimento_ativa} é um índice único
 * parcial sobre {@code (pedido_id) WHERE status = 'ATIVA'}. Uma segunda
 * tentativa não cria reserva duplicada: ela <b>viola a restrição</b> e o
 * serviço responde 500. O retry trocaria uma resposta perdida (reserva feita,
 * pedido criável) por um erro de banco que a SAGA lê como falha e compensa —
 * desfazendo uma reserva que estava correta.
 *
 * <p>{@link #liberarAtendimento} é a compensação, e repetir é seguro por
 * construção: o {@code UPDATE ... WHERE status='ATIVA'} muda zero linhas na
 * segunda vez. Tem retry pelo mesmo motivo da devolução de estoque — é a
 * chamada que roda quando algo já falhou.
 */
@Component
public class EntregaCliente {

    public static final String SERVICO = "entrega";

    private final RestClient http;

    public EntregaCliente(RestClient.Builder builder,
            @Value("${servicos.entrega.url}") String url,
            @Value("${servicos.remoto.timeout-conexao-ms:2000}") long conexaoMs,
            @Value("${servicos.remoto.timeout-leitura-ms:3000}") long leituraMs) {
        this.http = HttpRemoto.para(builder, SERVICO, url,
            Duration.ofMillis(conexaoMs), Duration.ofMillis(leituraMs));
    }

    @CircuitBreaker(name = SERVICO)
    @Retry(name = SERVICO)
    public void verificarDisponibilidade(long horarioId, String data, long compradorId, long vendedorId) {
        http.get().uri(u -> u.path("/interno/atendimentos/disponibilidade")
                .queryParam("horarioId", horarioId)
                .queryParam("data", data)
                .queryParam("compradorId", compradorId)
                .queryParam("vendedorId", vendedorId)
                .build())
            .retrieve().toBodilessEntity();
    }

    /** Sem {@code @Retry}: o índice único parcial recusa a segunda tentativa. */
    @CircuitBreaker(name = SERVICO)
    public void reservarAtendimento(long pedidoId, long compradorId, long vendedorId, long horarioId, String dataRetirada) {
        http.post().uri("/interno/atendimentos")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("pedidoId", pedidoId, "compradorId", compradorId, "vendedorId", vendedorId,
                "horarioId", horarioId, "dataRetirada", dataRetirada))
            .retrieve().toBodilessEntity();
    }

    @CircuitBreaker(name = SERVICO)
    @Retry(name = SERVICO)
    public void liberarAtendimento(long pedidoId) {
        http.delete().uri("/interno/atendimentos/{pedidoId}", pedidoId).retrieve().toBodilessEntity();
    }
}
