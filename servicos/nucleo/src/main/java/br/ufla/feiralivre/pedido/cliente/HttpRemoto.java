package br.ufla.feiralivre.pedido.cliente;

import java.time.Duration;

import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.RestClient;

import br.ufla.feiralivre.observabilidade.Correlacao;

/**
 * Monta o {@link RestClient} de um serviço remoto com as três coisas que o D7
 * exigiu que nenhuma chamada saísse sem:
 *
 * <ol>
 *   <li><b>Timeout.</b> Antes não havia nenhum. Um serviço que aceita a
 *       conexão e nunca responde prendia a thread do núcleo para sempre — e é
 *       pior que um serviço caído, porque a thread presa não volta: com
 *       tráfego, o pool do Tomcat esvazia e o núcleo inteiro para de
 *       responder, inclusive nas rotas que não dependem de ninguém. Timeout
 *       é o que transforma "o sistema travou" em "um pedido falhou".</li>
 *   <li><b>O cabeçalho de correlação</b>, propagado para o próximo serviço.
 *       Sem ele o rastro morre na primeira fronteira.</li>
 *   <li><b>A tradução do erro</b> em {@link FalhaDoServico} (5xx) ou
 *       {@code ResponseStatusException} (4xx), que é o que o circuit breaker
 *       usa para separar serviço doente de resposta de negócio.</li>
 * </ol>
 *
 * <p>O timeout de leitura é <b>menor</b> que o do breaker por construção: o
 * breaker só conta falha depois que a chamada termina, então uma chamada sem
 * timeout nunca chegaria a abrir o circuito. Timeout primeiro, breaker depois.
 */
final class HttpRemoto {

    private HttpRemoto() { }

    static RestClient para(RestClient.Builder builder, String servico, String url,
            Duration conexao, Duration leitura) {
        ClientHttpRequestFactorySettings ajustes = ClientHttpRequestFactorySettings.defaults()
            .withConnectTimeout(conexao)
            .withReadTimeout(leitura);
        return builder.clone()
            .baseUrl(url)
            .requestFactory(ClientHttpRequestFactoryBuilder.detect().build(ajustes))
            .requestInterceptor((requisicao, corpo, execucao) -> {
                String id = Correlacao.atual();
                if (id != null) requisicao.getHeaders().set(Correlacao.CABECALHO, id);
                return execucao.execute(requisicao, corpo);
            })
            .defaultStatusHandler(HttpStatusCode::isError,
                (requisicao, resposta) -> ErroRemoto.repassar(servico, requisicao, resposta))
            .build();
    }
}
