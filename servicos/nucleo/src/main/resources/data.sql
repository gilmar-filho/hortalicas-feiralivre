-- Seed OBRIGATORIO: sem a linha de pedido_sequencia o primeiro pedido nao
-- tem de onde tirar um id. Nada aqui e dado de demonstracao, e nada aqui tem
-- credencial -- e por isso que este arquivo carrega tambem em producao.
INSERT OR IGNORE INTO pedido_sequencia (id, valor) VALUES (1, 0);
