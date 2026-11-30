package br.ufla.feiralivre.mensageria;

import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import br.ufla.feiralivre.consulta.service.ProjecaoPedidoService;

/**
 * A boca da fila da projeção (D6). Uma fila, quatro chaves de roteamento,
 * dois publicadores — e nenhuma regra aqui: a decisão de o que fazer com cada
 * tipo mora no {@link ProjecaoPedidoService}, que é onde o replay também
 * entra. Consumidor fino de propósito: assim o replay exercita exatamente o
 * mesmo código que o broker exercita, e não uma segunda implementação parecida.
 */
@Component
public class ProjecaoPedidoConsumer {
    private final ProjecaoPedidoService projecao;

    public ProjecaoPedidoConsumer(ProjecaoPedidoService projecao) { this.projecao = projecao; }

    @RabbitListener(queues = MensageriaConfig.FILA_PROJECAO_PEDIDOS)
    public void consumir(String payload) {
        projecao.aceitar(payload);
    }
}
