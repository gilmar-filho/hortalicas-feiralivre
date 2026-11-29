package br.ufla.feiralivre.mensageria;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Relê do outbox do núcleo — gêmeo do da Entrega (D4). Publica o que a
 * transação de negócio gravou como PENDENTE e só então marca PUBLICADO:
 * broker fora do ar atrasa o evento, nunca derruba a criação do pedido. Se a
 * marcação falhar depois do envio, o evento é publicado de novo e o
 * consumidor descarta a duplicata pelo id.
 */
@Component
public class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int LOTE = 20;

    private final OutboxRepository outbox;
    private final RabbitTemplate rabbit;
    private final boolean ativo;

    public OutboxRelay(OutboxRepository outbox, RabbitTemplate rabbit,
            @Value("${mensageria.relay.ativo:true}") boolean ativo) {
        this.outbox = outbox;
        this.rabbit = rabbit;
        this.ativo = ativo;
    }

    @Scheduled(fixedDelayString = "${mensageria.relay.intervalo-ms:1000}")
    public void publicarPendentes() {
        if (!ativo) return;
        List<Map<String, Object>> pendentes = outbox.pendentes(LOTE);
        for (Map<String, Object> evento : pendentes) {
            String eventoId = String.valueOf(evento.get("evento_id"));
            try {
                String roteamento = MensageriaConfig.roteamento(String.valueOf(evento.get("tipo")));
                rabbit.convertAndSend(MensageriaConfig.EXCHANGE, roteamento, String.valueOf(evento.get("payload")));
                outbox.marcarPublicado(eventoId);
            } catch (RuntimeException e) {
                outbox.registrarErro(eventoId, truncar(e));
                log.warn("Outbox: publicação do evento {} falhou e será repetida: {}", eventoId, e.getMessage());
            }
        }
    }

    private static String truncar(Exception e) {
        String erro = String.valueOf(e.getMessage());
        return erro.length() > 300 ? erro.substring(0, 300) : erro;
    }
}
