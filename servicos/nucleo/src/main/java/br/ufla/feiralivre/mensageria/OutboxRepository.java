package br.ufla.feiralivre.mensageria;

import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import br.ufla.feiralivre.observabilidade.Correlacao;

/**
 * O outbox do núcleo. Mora em módulo próprio, e não dentro do repositório do
 * Pedido, porque o relê precisa dele sem precisar do Pedido — e porque o
 * próximo agregado que publicar evento entra aqui sem tocar em Pedido.
 */
@Repository
public class OutboxRepository {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public OutboxRepository(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    /**
     * Grava o evento na transação de QUEM CHAMOU. Sem commit próprio, de
     * propósito: o evento e o efeito de negócio são a mesma decisão, e é essa
     * atomicidade que faz o outbox valer alguma coisa.
     */
    public String publicar(String tipo, long agregadoId, Map<String, Object> dados) {
        String eventoId = UUID.randomUUID().toString();
        db.update("INSERT INTO outbox_evento (evento_id,tipo,agregado_id,payload) VALUES (?,?,?,?)",
            eventoId, tipo, agregadoId, serializar(eventoId, tipo, dados));
        return eventoId;
    }

    public List<Map<String, Object>> pendentes(int limite) {
        return db.queryForList(
            "SELECT evento_id, tipo, payload FROM outbox_evento WHERE status='PENDENTE' ORDER BY id LIMIT ?", limite);
    }

    public void marcarPublicado(String eventoId) {
        db.update("UPDATE outbox_evento SET status='PUBLICADO', publicado_em=datetime('now'), ultimo_erro=NULL WHERE evento_id=?", eventoId);
    }

    public void registrarErro(String eventoId, String erro) {
        db.update("UPDATE outbox_evento SET tentativas=tentativas+1, ultimo_erro=? WHERE evento_id=?", erro, eventoId);
    }

    /**
     * O envelope carrega o id de correlacao (D7), e esse campo e o que faz o
     * rastreio sobreviver ao outbox. Sem ele o rastro termina aqui: a
     * requisicao responde, a thread volta para o pool, e quando o rele publica
     * -- segundos depois, em outra thread, sem requisicao nenhuma -- nao existe
     * mais contexto para propagar. O id dentro do payload e o unico que liga a
     * linha de log da projecao ao POST que criou o pedido.
     */
    private String serializar(String eventoId, String tipo, Map<String, Object> dados) {
        Map<String, Object> evento = new LinkedHashMap<>();
        evento.put("eventoId", eventoId);
        evento.put("tipo", tipo);
        evento.put("ocorridoEm", Instant.now().toString());
        evento.put(Correlacao.CAMPO_NO_EVENTO, Correlacao.atual());
        evento.put("dados", dados);
        try {
            return json.writeValueAsString(evento);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
