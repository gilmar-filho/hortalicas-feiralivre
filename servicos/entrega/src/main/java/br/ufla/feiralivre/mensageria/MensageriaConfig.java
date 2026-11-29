package br.ufla.feiralivre.mensageria;

import java.util.Map;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Topologia da mensageria, declarada de forma idempotente por cada serviço:
 * qualquer um que suba primeiro garante exchange, fila e binding no broker.
 *
 * <p>Cada serviço declara a exchange e as SUAS filas. A fila da projeção do
 * D6 é declarada pelo núcleo, que é quem a consome — este serviço só publica.
 */
@Configuration
@EnableScheduling
public class MensageriaConfig {
    public static final String EXCHANGE = "feira.eventos";
    public static final String ROTEAMENTO_RETIRADA_CONFIRMADA = "retirada.confirmada";
    public static final String ROTEAMENTO_ATENDIMENTO_RESERVADO = "atendimento.reservado";
    public static final String ROTEAMENTO_ATENDIMENTO_LIBERADO = "atendimento.liberado";
    public static final String FILA_RETIRADA_CONFIRMADA = "producao.retirada-confirmada";

    /**
     * O relê precisa saber a chave de roteamento de cada tipo de evento. Com
     * mais de um tipo no mesmo outbox, deixar a chave fixa no relê publicaria
     * o evento novo na chave do antigo — e ele chegaria no consumidor errado,
     * sem erro nenhum. Tipo sem chave registrada falha de propósito: é melhor
     * o relê repetir a tentativa e registrar o erro do que publicar na chave
     * de outro evento.
     */
    private static final Map<String, String> ROTEAMENTO_POR_TIPO = Map.of(
        "RetiradaConfirmada", ROTEAMENTO_RETIRADA_CONFIRMADA,
        "AtendimentoReservado", ROTEAMENTO_ATENDIMENTO_RESERVADO,
        "AtendimentoLiberado", ROTEAMENTO_ATENDIMENTO_LIBERADO);

    public static String roteamento(String tipo) {
        String chave = ROTEAMENTO_POR_TIPO.get(tipo);
        if (chave == null) throw new IllegalStateException("Evento sem chave de roteamento declarada: " + tipo);
        return chave;
    }

    @Bean
    public Declarables topologia() {
        return new Declarables(
            new TopicExchange(EXCHANGE, true, false),
            new Queue(FILA_RETIRADA_CONFIRMADA, true),
            new Binding(FILA_RETIRADA_CONFIRMADA, Binding.DestinationType.QUEUE, EXCHANGE, ROTEAMENTO_RETIRADA_CONFIRMADA, null)
        );
    }
}
