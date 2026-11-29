package br.ufla.feiralivre.observabilidade;

import java.io.IOException;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * A borda de entrada do rastreio: toda requisição entra com um id de
 * correlação no MDC — o que veio no cabeçalho, ou um novo.
 *
 * <p>Três detalhes que não são decoração:
 *
 * <ul>
 *   <li><b>Prioridade máxima</b> ({@code @Order}), para que o id exista antes
 *       de qualquer outro filtro poder logar algo.</li>
 *   <li>O id volta no <b>cabeçalho da resposta</b>. É o que permite a quem
 *       chamou — navegador, teste, {@code curl} — dizer "procure por este id
 *       no log" sem adivinhar.</li>
 *   <li>A limpeza fica no {@code finally}. O contêiner reaproveita threads de
 *       um pool: sem limpar, a próxima requisição herda o id da anterior e os
 *       logs passam a mentir de um jeito que ninguém desconfia.</li>
 * </ul>
 *
 * <p>Esta classe é <b>idêntica</b> nos três serviços, de propósito. Um módulo
 * compartilhado acoplaria os deploys dos três por 40 linhas (ver ADR-0003 e
 * ADR-0004, que escolheram serviços independentes); a duplicação é o preço
 * declarado dessa escolha.
 */
@Component
@Order(Integer.MIN_VALUE)
public class CorrelacaoFiltro extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest requisicao, HttpServletResponse resposta, FilterChain cadeia)
            throws ServletException, IOException {
        try {
            resposta.setHeader(Correlacao.CABECALHO, Correlacao.definir(requisicao.getHeader(Correlacao.CABECALHO)));
            cadeia.doFilter(requisicao, resposta);
        } finally {
            Correlacao.limpar();
        }
    }
}
