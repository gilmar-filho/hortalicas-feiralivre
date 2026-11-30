package br.ufla.feiralivre.observabilidade;

import java.util.UUID;

import org.slf4j.MDC;

/**
 * O id de correlação da operação em curso, guardado no MDC do SLF4J para que
 * TODA linha de log do serviço o carregue sem ninguém precisar passá-lo de
 * método em método (ver o {@code logging.pattern.level} em
 * {@code application.properties}).
 *
 * <p>Por que um id próprio e não o traceId de uma biblioteca de tracing: o
 * caminho crítico deste sistema atravessa um <b>outbox</b>. A transação que
 * grava o evento termina, a requisição HTTP responde, e só depois um relê
 * agendado publica no broker. Nesse ponto não existe mais requisição nem
 * thread de origem — qualquer propagação automática por contexto de thread ou
 * por cabeçalho de mensagem já perdeu o rastro. Um id que viaja <b>dentro do
 * payload do evento</b> sobrevive à travessia, e é o único que liga a linha de
 * log da projeção ao POST que criou o pedido. Ver o ADR-0012.
 */
public final class Correlacao {

    /** Cabeçalho na borda (navegador → gateway) e entre serviços. */
    public static final String CABECALHO = "X-Correlation-Id";

    /** Chave no MDC; o padrão de log em todos os três serviços lê este nome. */
    public static final String CHAVE = "correlacao";

    /** Campo do envelope do evento, que é como o id atravessa o outbox. */
    public static final String CAMPO_NO_EVENTO = "correlacaoId";

    private static final int LIMITE = 64;

    private Correlacao() { }

    public static String atual() {
        return MDC.get(CHAVE);
    }

    public static String nova() {
        return UUID.randomUUID().toString();
    }

    /**
     * Aceita o id que chegou de fora, ou gera um. O valor recebido é
     * <b>saneado</b>: ele vai para dentro de linhas de log, e um id com
     * quebra de linha permitiria a quem chama inventar uma linha de log
     * inteira (log forging). Caracteres fora de {@code [A-Za-z0-9_.-]} são
     * descartados e o resto é truncado.
     */
    public static String definir(String recebido) {
        String id = sanear(recebido);
        MDC.put(CHAVE, id);
        return id;
    }

    public static void limpar() {
        MDC.remove(CHAVE);
    }

    private static String sanear(String recebido) {
        if (recebido == null) return nova();
        String limpo = recebido.replaceAll("[^A-Za-z0-9_.-]", "");
        if (limpo.isEmpty()) return nova();
        return limpo.length() > LIMITE ? limpo.substring(0, LIMITE) : limpo;
    }
}
