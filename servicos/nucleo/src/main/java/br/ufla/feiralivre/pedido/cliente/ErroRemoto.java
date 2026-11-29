package br.ufla.feiralivre.pedido.cliente;

import java.io.IOException;

import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Traduz a resposta de erro do serviço remoto em uma das DUAS exceções que o
 * núcleo distingue desde o D7:
 *
 * <ul>
 *   <li><b>4xx → {@link ResponseStatusException}</b>: o serviço respondeu, e a
 *       resposta é "não". Produto inativo, estoque insuficiente, janela cheia.
 *       Status e mensagem são repassados ao front exatamente como antes. O
 *       circuit breaker <b>ignora</b> este caso: uma feira cheia não é um
 *       serviço doente, e contar 409 como falha derrubaria a Entrega
 *       justamente no dia de maior movimento.</li>
 *   <li><b>5xx → {@link FalhaDoServico}</b>: o serviço está doente. É o que o
 *       breaker conta e o que o retry repete, quando a operação permite
 *       repetir.</li>
 * </ul>
 *
 * <p>A separação é por TIPO, e não por um predicado de falha: fica visível na
 * configuração do breaker e no nome da exceção, em vez de morar num lambda que
 * ninguém lê.
 */
final class ErroRemoto {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ErroRemoto() { }

    static void repassar(String servico, HttpRequest requisicao, ClientHttpResponse resposta) throws IOException {
        String mensagem = mensagem(resposta);
        if (resposta.getStatusCode().is5xxServerError())
            throw new FalhaDoServico(servico, servico + " respondeu " + resposta.getStatusCode().value()
                + (mensagem == null ? "" : ": " + mensagem));
        throw new ResponseStatusException(resposta.getStatusCode(), mensagem);
    }

    private static String mensagem(ClientHttpResponse resposta) throws IOException {
        JsonNode corpo = JSON.readTree(resposta.getBody());
        return corpo == null ? null : corpo.path("message").asText(null);
    }
}
