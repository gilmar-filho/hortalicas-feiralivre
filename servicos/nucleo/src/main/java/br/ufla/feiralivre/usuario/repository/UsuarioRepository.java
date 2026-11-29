package br.ufla.feiralivre.usuario.repository;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UsuarioRepository {
    private final JdbcTemplate db;
    public UsuarioRepository(JdbcTemplate db) { this.db = db; }
    /**
     * Colunas NOMEADAS, nunca SELECT *. Este metodo e a resposta de
     * GET /api/usuario/atual e de POST /api/usuario, e com o asterisco a
     * coluna senha ia junto -- a API devolvia a senha do usuario em texto puro
     * para qualquer um que soubesse um id. O asterisco tambem traria de graca
     * qualquer coluna sensivel que alguem acrescente ao schema amanha.
     */
    public Map<String, Object> buscar(long id) { return db.queryForMap("SELECT id, nome, email FROM usuario WHERE id=?", id); }
    public Map<String, Object> criar(Map<String, Object> dados) { db.update("INSERT INTO usuario (nome,email,senha) VALUES (?,?,?)", dados.get("nome"), dados.get("email"), dados.get("senha")); return buscar(db.queryForObject("SELECT last_insert_rowid()", Long.class)); }
    public List<Map<String, Object>> autenticar(Map<String, Object> dados) { return db.queryForList("SELECT id,nome,email FROM usuario WHERE email=? AND senha=?", dados.get("email"), dados.get("senha")); }
    public void migrarSenha() { try { db.execute("ALTER TABLE usuario ADD COLUMN senha TEXT NOT NULL DEFAULT '123456'"); } catch (Exception ignored) { } }
}
