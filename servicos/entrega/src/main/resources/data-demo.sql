-- Dados de DEMONSTRACAO (local e janela de retirada). Nao carregam em producao: ver
-- SEED_LOCATIONS em compose.prod.yaml.
INSERT OR IGNORE INTO local_retirada (id, usuario_id, nome, endereco) VALUES (1, 1, 'Feira Central', 'Praça da Matriz, 100 - Centro');
INSERT OR IGNORE INTO horario_retirada (id, local_retirada_id, dia_semana, hora_inicio, hora_fim, capacidade_atendimento) VALUES (1, 1, 6, '08:00', '12:00', 3);
