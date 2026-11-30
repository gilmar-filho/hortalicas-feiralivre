package br.ufla.feiralivre.observabilidade;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * A borda de entrada do rastreio: toda requisição entra com um id de
 * correlação no MDC — o que veio no cabeçalho, ou um novo — e sai registrada
 * numa linha de log que carrega esse id.
 *
 * <p>Cinco detalhes que não são decoração:
 *
 * <ul>
 *   <li><b>Prioridade máxima</b> ({@code @Order}), para que o id exista antes
 *       de qualquer outro filtro poder logar algo.</li>
 *   <li>O id volta no <b>cabeçalho da resposta</b>. É o que permite a quem
 *       chamou — navegador, teste, {@code curl} — dizer "procure por este id
 *       no log" sem adivinhar.</li>
 *   <li><b>Uma linha por requisição.</b> Sem ela, o rastreio existe e não é
 *       demonstrável: Produção e Entrega recebem o id no cabeçalho, põem no
 *       MDC e <i>não escrevem log nenhum</i> no caminho do pedido — então
 *       procurar o id no log dos dois não achava nada, e um rastreio que não
 *       se acha é igual a não ter rastreio. O id é o que liga esta linha às
 *       dos outros dois serviços.</li>
 *   <li>A linha é escrita <b>antes</b> de {@code Correlacao.limpar()}, e os
 *       dois estão no mesmo {@code finally}. Invertido, a linha sai sem o id —
 *       justamente a linha que existe para carregá-lo.</li>
 *   <li><b>O caminho vai sem a query string</b>, de propósito: ela é a parte
 *       da URL em que dado de quem usa o sistema aparece sem ninguém decidir,
 *       e log é o lugar mais fácil de esquecer que se está guardando algo.
 *       O {@code /actuator} fica de fora porque o healthcheck do Compose bate
 *       nele a cada poucos segundos — ruído que esconderia o rastro que a
 *       linha existe para mostrar.</li>
 * </ul>
 *
 * <p>Esta classe é <b>idêntica</b> nos três serviços, de propósito. Um módulo
 * compartilhado acoplaria os deploys dos três por 40 linhas (ver ADR-0003 e
 * ADR-0004, que escolheram serviços independentes); a duplicação é o preço
 * declarado dessa escolha, e está declarada no {@code sonar.cpd.exclusions}.
 */
@Component
@Order(Integer.MIN_VALUE)
public class CorrelacaoFiltro extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(CorrelacaoFiltro.class);

    @Override
    protected void doFilterInternal(HttpServletRequest requisicao, HttpServletResponse resposta, FilterChain cadeia)
            throws ServletException, IOException {
        long inicio = System.currentTimeMillis();
        try {
            resposta.setHeader(Correlacao.CABECALHO, Correlacao.definir(requisicao.getHeader(Correlacao.CABECALHO)));
            cadeia.doFilter(requisicao, resposta);
        } finally {
            if (!requisicao.getRequestURI().startsWith("/actuator")) {
                log.info("{} {} -> {} em {}ms", requisicao.getMethod(), requisicao.getRequestURI(),
                        resposta.getStatus(), System.currentTimeMillis() - inicio);
            }
            Correlacao.limpar();
        }
    }
}
