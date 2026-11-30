-- Seed de DEMONSTRACAO. Nao carrega em producao (ver SEED_LOCATIONS em
-- compose.prod.yaml): este usuario nasce com a senha padrao declarada no
-- schema, e um usuario de senha conhecida em producao e porta aberta.
INSERT OR IGNORE INTO usuario (id, nome, email) VALUES (1, 'Ana Feira', 'ana@feira.local');
