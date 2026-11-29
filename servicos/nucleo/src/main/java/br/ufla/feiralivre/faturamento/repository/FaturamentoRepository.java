package br.ufla.feiralivre.faturamento.repository;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class FaturamentoRepository {
    private final JdbcTemplate db;

    public FaturamentoRepository(JdbcTemplate db) { this.db = db; }

    public long criar(long pedidoId, double valor) {
        db.update("INSERT INTO fatura (pedido_id,valor,status) VALUES (?,?, 'PENDENTE')", pedidoId, valor);
        return db.queryForObject("SELECT last_insert_rowid()", Long.class);
    }

    /**
     * O id do usuario vai como PARAMETRO. So o fragmento da clausula muda com a
     * visao, e ele e um de dois textos fixos escolhidos aqui -- a entrada do
     * usuario nunca entra na string da consulta.
     */
    public List<Map<String, Object>> listar(String visao, long usuarioId) {
        String filtro = "vendedor".equals(visao)
            ? "EXISTS (SELECT 1 FROM item_pedido i WHERE i.pedido_id=p.id AND i.vendedor_id=?)"
            : "p.comprador_id=?";
        String sql = "SELECT f.id, f.pedido_id, f.valor, f.status, u.nome comprador_nome, u.email comprador_email, p.status pedido_status, p.data_pedido, "
            + "(SELECT group_concat(i.produto_nome || ' | qtd: ' || i.quantidade || ' | unitário: R$ ' || i.preco_unitario, char(10)) FROM item_pedido i WHERE i.pedido_id=p.id) produtos "
            + "FROM fatura f JOIN pedido p ON p.id=f.pedido_id JOIN usuario u ON u.id=p.comprador_id WHERE " + filtro + " ORDER BY f.id DESC";
        return db.queryForList(sql, usuarioId);
    }

    public Map<String, Object> atualizar(long id, double valor, String status) {
        db.update("UPDATE fatura SET valor=?, status=? WHERE id=?", valor, status, id);
        return db.queryForMap("SELECT * FROM fatura WHERE id=?", id);
    }
}
