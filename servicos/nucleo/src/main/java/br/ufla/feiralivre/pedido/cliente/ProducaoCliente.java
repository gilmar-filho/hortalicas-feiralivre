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
 * Cliente da Produção, com resiliência declarada método a método (D7).
 *
 * <p><b>A decisão que define este arquivo: o retry é por OPERAÇÃO, não por
 * serviço.</b> Repetir só é seguro quando repetir não muda o resultado, e aqui
 * as operações se dividem em duas classes bem diferentes:
 *
 * <ul>
 *   <li>{@link #produto(long)} é uma <b>leitura</b>: repetir é inofensivo.</li>
 *   <li>{@link #devolverEstoque(long)} é a <b>compensação da SAGA</b>, e o
 *       ADR-0010 já exigia que ela fosse idempotente — devolver duas vezes não
 *       aumenta o estoque. Esta é a chamada que MAIS precisa de retry: ela roda
 *       quando algo já deu errado, e desistir dela deixa estoque preso num
 *       pedido que não existe.</li>
 *   <li>{@link #reservarEstoque} <b>não tem retry, e não é esquecimento</b>.
 *       {@code ProducaoService.reservar} aloca lote por lote por FEFO e grava
 *       linha nova em {@code reserva_estoque} a cada chamada: repetir reserva o
 *       estoque DUAS vezes. E a repetição mais perigosa é justamente a por
 *       timeout — o serviço recebeu, executou, e só a resposta se perdeu. O
 *       retry transformaria uma resposta perdida em estoque sumido, sem erro em
 *       lugar nenhum. Um retry seguro aqui exigiria a reserva aceitar chave de
 *       idempotência, que é mudança de contrato e de outro desafio.</li>
 * </ul>
 *
 * <p>O circuit breaker, ao contrário, vale para <b>todas</b> as chamadas: ele
 * não repete nada, só recusa rápido quando o serviço já demonstrou estar fora.
 * Não há caso em que esperar o timeout de um serviço notoriamente doente seja
 * melhor que falhar agora.
 */
@Component
public class ProducaoCliente {

    public static final String SERVICO = "producao";

    private final RestClient http;

    public ProducaoCliente(RestClient.Builder builder,
            @Value("${servicos.producao.url}") String url,
            @Value("${servicos.remoto.timeout-conexao-ms:2000}") long conexaoMs,
            @Value("${servicos.remoto.timeout-leitura-ms:3000}") long leituraMs) {
        this.http = HttpRemoto.para(builder, SERVICO, url,
            Duration.ofMillis(conexaoMs), Duration.ofMillis(leituraMs));
    }

    @CircuitBreaker(name = SERVICO)
    @Retry(name = SERVICO)
    public ProdutoResumo produto(long id) {
        return http.get().uri("/interno/produtos/{id}", id).retrieve().body(ProdutoResumo.class);
    }

    /** Sem {@code @Retry}: a reserva não é idempotente. Ver o javadoc da classe. */
    @CircuitBreaker(name = SERVICO)
    public void reservarEstoque(long pedidoId, long produtoId, int quantidade, String dataRetirada) {
        http.post().uri("/interno/reservas-estoque")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("pedidoId", pedidoId, "produtoId", produtoId, "quantidade", quantidade, "dataRetirada", dataRetirada))
            .retrieve().toBodilessEntity();
    }

    @CircuitBreaker(name = SERVICO)
    @Retry(name = SERVICO)
    public void devolverEstoque(long pedidoId) {
        http.delete().uri("/interno/reservas-estoque/{pedidoId}", pedidoId).retrieve().toBodilessEntity();
    }
}
