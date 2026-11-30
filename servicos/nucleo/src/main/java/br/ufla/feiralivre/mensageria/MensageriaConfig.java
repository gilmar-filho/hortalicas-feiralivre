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
 * Topologia da mensageria do núcleo, declarada de forma idempotente: quem
 * subir primeiro garante exchange, fila e bindings.
 *
 * <p>A fila da projeção do D6 é declarada aqui porque é o núcleo quem a
 * consome, e ela recebe eventos de DOIS publicadores (o próprio núcleo e a
 * Entrega) por CINCO chaves de roteamento. Uma fila só, e não uma por chave:
 * a projeção é uma, precisa dos cinco eventos, e processa cada um em uma
 * transação.
 */
@Configuration
@EnableScheduling
public class MensageriaConfig {
    public static final String EXCHANGE = "feira.eventos";

    public static final String ROTEAMENTO_PEDIDO_CRIADO = "pedido.criado";
    public static final String ROTEAMENTO_PEDIDO_STATUS_ALTERADO = "pedido.status-alterado";
    public static final String ROTEAMENTO_ATENDIMENTO_RESERVADO = "atendimento.reservado";
    public static final String ROTEAMENTO_ATENDIMENTO_LIBERADO = "atendimento.liberado";
    public static final String ROTEAMENTO_RETIRADA_CONFIRMADA = "retirada.confirmada";

    public static final String FILA_PROJECAO_PEDIDOS = "nucleo.projecao-pedidos";

    /**
     * O relê precisa saber a chave de roteamento de cada tipo. Com mais de um
     * tipo no mesmo outbox, deixar a chave fixa no relê publicaria o evento
     * novo na chave do antigo, e ele chegaria no consumidor errado sem erro
     * nenhum. Tipo sem chave registrada falha de propósito.
     */
    private static final Map<String, String> ROTEAMENTO_POR_TIPO = Map.of(
        "PedidoCriado", ROTEAMENTO_PEDIDO_CRIADO,
        "PedidoStatusAlterado", ROTEAMENTO_PEDIDO_STATUS_ALTERADO);

    public static String roteamento(String tipo) {
        String chave = ROTEAMENTO_POR_TIPO.get(tipo);
        if (chave == null) throw new IllegalStateException("Evento sem chave de roteamento declarada: " + tipo);
        return chave;
    }

    @Bean
    public Declarables topologia() {
        Queue projecao = new Queue(FILA_PROJECAO_PEDIDOS, true);
        TopicExchange exchange = new TopicExchange(EXCHANGE, true, false);
        return new Declarables(
            exchange,
            projecao,
            liga(projecao, exchange, ROTEAMENTO_PEDIDO_CRIADO),
            liga(projecao, exchange, ROTEAMENTO_PEDIDO_STATUS_ALTERADO),
            liga(projecao, exchange, ROTEAMENTO_ATENDIMENTO_RESERVADO),
            liga(projecao, exchange, ROTEAMENTO_ATENDIMENTO_LIBERADO),
            liga(projecao, exchange, ROTEAMENTO_RETIRADA_CONFIRMADA));
    }

    private static Binding liga(Queue fila, TopicExchange exchange, String chave) {
        return new Binding(fila.getName(), Binding.DestinationType.QUEUE, exchange.getName(), chave, null);
    }
}
