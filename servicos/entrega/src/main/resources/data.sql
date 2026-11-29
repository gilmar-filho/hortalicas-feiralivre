-- Este servico nao tem seed obrigatorio. O arquivo existe porque
-- SEED_LOCATIONS o aponta em producao, e um caminho inexistente em
-- spring.sql.init.data-locations derruba a subida.
--
-- O PRAGMA nao e enfeite: um script com SO comentarios e tratado como VAZIO
-- pelo Spring, que levanta "'script' must not be null or empty" e o servico
-- nao sobe. Precisa haver pelo menos um comando, e este e inofensivo e
-- idempotente (no SQLite o pragma vale por conexao).
PRAGMA foreign_keys = ON;
