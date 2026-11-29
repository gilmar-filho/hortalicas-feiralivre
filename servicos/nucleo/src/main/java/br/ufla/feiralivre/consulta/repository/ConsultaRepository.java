package br.ufla.feiralivre.consulta.repository;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * O lado de LEITURA do D6. Duas tabelas e nenhuma regra de negócio: a fita de
 * eventos aceitos ({@code evento_recebido}) e a projeção ({@code
 * pedido_consulta}), que é derivada dela e pode ser jogada fora e
 * reconstruída a qualquer momento.
 *
 * <p>Todo aplicador é um UPSERT que escreve só as SUAS colunas. É isso que
 * torna a projeção indiferente à ordem de chegada — ver a nota no
 * {@code schema.sql}.
 */
@Repository
public class ConsultaRepository {
    private final JdbcTemplate db;

    public ConsultaRepository(JdbcTemplate db) { this.db = db; }

    /**
     * Registra o evento na fita. Devolve 0 quando o id já estava lá: é a
     * idempotência do consumidor, na mesma transação do efeito na projeção.
     */
    public int registrar(String eventoId, String tipo, String payload) {
        return db.update("INSERT OR IGNORE INTO evento_recebido (evento_id,tipo,payload) VALUES (?,?,?)", eventoId, tipo, payload);
    }

    public List<Map<String, Object>> fita() {
        return db.queryForList("SELECT evento_id, tipo, payload FROM evento_recebido ORDER BY id");
    }

    public void esvaziarProjecao() {
        db.update("DELETE FROM pedido_consulta");
    }

    public void aplicarPedidoCriado(long pedidoId, long compradorId, String compradorNome, long vendedorId,
            String produtos, int quantidade, double valorTotal, String status, String dataPedido,
            Long faturaId, Double faturaValor, String faturaStatus) {
        db.update("""
            INSERT INTO pedido_consulta (pedido_id, pedido_criado, comprador_id, comprador_nome, vendedor_id,
                                         produtos, quantidade, valor_total, status, data_pedido,
                                         fatura_id, fatura_valor, fatura_status, atualizado_em)
            VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, datetime('now'))
            ON CONFLICT(pedido_id) DO UPDATE SET
                pedido_criado = 1,
                comprador_id = excluded.comprador_id, comprador_nome = excluded.comprador_nome,
                vendedor_id = excluded.vendedor_id, produtos = excluded.produtos,
                quantidade = excluded.quantidade, valor_total = excluded.valor_total,
                status = excluded.status, data_pedido = excluded.data_pedido,
                fatura_id = excluded.fatura_id, fatura_valor = excluded.fatura_valor,
                fatura_status = excluded.fatura_status, atualizado_em = datetime('now')
            """,
            pedidoId, compradorId, compradorNome, vendedorId, produtos, quantidade, valorTotal, status, dataPedido,
            faturaId, faturaValor, faturaStatus);
    }

    public void aplicarStatusAlterado(long pedidoId, String status, String faturaStatus) {
        db.update("""
            INSERT INTO pedido_consulta (pedido_id, status, fatura_status, atualizado_em)
            VALUES (?, ?, ?, datetime('now'))
            ON CONFLICT(pedido_id) DO UPDATE SET
                status = excluded.status, fatura_status = excluded.fatura_status, atualizado_em = datetime('now')
            """, pedidoId, status, faturaStatus);
    }

    public void aplicarAtendimentoReservado(long pedidoId, String status, String data, String horaInicio,
            String horaFim, String localNome, String localEndereco) {
        db.update("""
            INSERT INTO pedido_consulta (pedido_id, retirada_status, retirada_data, retirada_hora_inicio,
                                         retirada_hora_fim, retirada_local_nome, retirada_local_endereco, atualizado_em)
            VALUES (?, ?, ?, ?, ?, ?, ?, datetime('now'))
            ON CONFLICT(pedido_id) DO UPDATE SET
                retirada_status = excluded.retirada_status, retirada_data = excluded.retirada_data,
                retirada_hora_inicio = excluded.retirada_hora_inicio, retirada_hora_fim = excluded.retirada_hora_fim,
                retirada_local_nome = excluded.retirada_local_nome,
                retirada_local_endereco = excluded.retirada_local_endereco, atualizado_em = datetime('now')
            """, pedidoId, status, data, horaInicio, horaFim, localNome, localEndereco);
    }

    /**
     * Confirmar a retirada e liberar a vaga mudam a MESMA coluna, cada um para
     * o seu valor. Upsert aqui também, para o caso de o evento chegar antes do
     * AtendimentoReservado — a linha nasce com o status e espera o resto.
     */
    public void aplicarStatusDaRetirada(long pedidoId, String status) {
        db.update("""
            INSERT INTO pedido_consulta (pedido_id, retirada_status, atualizado_em)
            VALUES (?, ?, datetime('now'))
            ON CONFLICT(pedido_id) DO UPDATE SET
                retirada_status = excluded.retirada_status, atualizado_em = datetime('now')
            """, pedidoId, status);
    }

    /**
     * A consulta que substitui a composição no navegador. {@code
     * pedido_criado = 1} é o filtro que esconde a linha parcial — a que tem
     * retirada e nenhum pedido, deixada por uma SAGA compensada ou por um
     * evento que chegou antes do seu par.
     */
    public List<Map<String, Object>> pedidosDoComprador(long compradorId) {
        return db.queryForList("""
            SELECT pedido_id, comprador_id, comprador_nome, vendedor_id, produtos, quantidade,
                   valor_total, status, data_pedido, fatura_id, fatura_valor, fatura_status,
                   retirada_status, retirada_data, retirada_hora_inicio, retirada_hora_fim,
                   retirada_local_nome, retirada_local_endereco, atualizado_em
              FROM pedido_consulta
             WHERE comprador_id = ? AND pedido_criado = 1
             ORDER BY pedido_id DESC
            """, compradorId);
    }

    public int linhasVisiveis() {
        return db.queryForObject("SELECT COUNT(*) FROM pedido_consulta WHERE pedido_criado = 1", Integer.class);
    }

    public int eventosNaFita() {
        return db.queryForObject("SELECT COUNT(*) FROM evento_recebido", Integer.class);
    }
}
