PRAGMA foreign_keys = ON;
CREATE TABLE IF NOT EXISTS usuario (id INTEGER PRIMARY KEY, nome TEXT NOT NULL, email TEXT NOT NULL UNIQUE, senha TEXT NOT NULL DEFAULT '123456');
CREATE TABLE IF NOT EXISTS pedido (id INTEGER PRIMARY KEY, comprador_id INTEGER NOT NULL, status TEXT NOT NULL, valor_total REAL NOT NULL, data_pedido TEXT NOT NULL, FOREIGN KEY(comprador_id) REFERENCES usuario(id));
CREATE TABLE IF NOT EXISTS pedido_sequencia (id INTEGER PRIMARY KEY, valor INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS item_pedido (id INTEGER PRIMARY KEY AUTOINCREMENT, pedido_id INTEGER NOT NULL, produto_id INTEGER NOT NULL, produto_nome TEXT NOT NULL, vendedor_id INTEGER NOT NULL, quantidade INTEGER NOT NULL, preco_unitario REAL NOT NULL, subtotal REAL NOT NULL, FOREIGN KEY(pedido_id) REFERENCES pedido(id));
CREATE TABLE IF NOT EXISTS fatura (id INTEGER PRIMARY KEY AUTOINCREMENT, pedido_id INTEGER NOT NULL, valor REAL NOT NULL, status TEXT NOT NULL, FOREIGN KEY(pedido_id) REFERENCES pedido(id));

-- D6 (CQRS): o lado de ESCRITA publica pelo outbox transacional, igual ao D4.
CREATE TABLE IF NOT EXISTS outbox_evento (id INTEGER PRIMARY KEY AUTOINCREMENT, evento_id TEXT NOT NULL UNIQUE, tipo TEXT NOT NULL, agregado_id INTEGER NOT NULL, payload TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDENTE', tentativas INTEGER NOT NULL DEFAULT 0, ultimo_erro TEXT, criado_em TEXT NOT NULL DEFAULT (datetime('now')), publicado_em TEXT);

-- D6: o log de eventos ACEITOS pela projeção. Faz dois trabalhos de propósito:
-- a chave única do evento_id é a idempotência do consumidor (duplicata entra e
-- não reprocessa) e a mesma tabela é a fita de onde o replay reconstrói a
-- projeção do zero. Uma tabela só, porque são a mesma informação: tudo que a
-- projeção já viu, na ordem em que viu.
CREATE TABLE IF NOT EXISTS evento_recebido (id INTEGER PRIMARY KEY AUTOINCREMENT, evento_id TEXT NOT NULL UNIQUE, tipo TEXT NOT NULL, payload TEXT NOT NULL, recebido_em TEXT NOT NULL DEFAULT (datetime('now')));

-- D6: o READ MODEL. Linha única por pedido, com tudo que a tela de pedidos
-- mostra — inclusive o que vem de OUTRO serviço (local e janela de retirada,
-- da Entrega). Nenhuma coluna aqui é escrita pela transação do pedido: todas
-- chegam por evento.
--
-- pedido_criado é o que resolve a ORDEM. Na SAGA a Entrega reserva ANTES de o
-- núcleo gravar o pedido, então AtendimentoReservado costuma chegar primeiro.
-- Cada evento faz upsert só das SUAS colunas, e a consulta só mostra a linha
-- quando o PedidoCriado chegou. Assim a ordem de chegada deixa de importar, e
-- a SAGA compensada (que reservou e nunca criou o pedido) fica com uma linha
-- parcial que ninguém vê.
CREATE TABLE IF NOT EXISTS pedido_consulta (
  pedido_id INTEGER PRIMARY KEY,
  pedido_criado INTEGER NOT NULL DEFAULT 0,
  comprador_id INTEGER, comprador_nome TEXT, vendedor_id INTEGER,
  produtos TEXT, quantidade INTEGER, valor_total REAL,
  status TEXT, data_pedido TEXT,
  fatura_id INTEGER, fatura_valor REAL, fatura_status TEXT,
  retirada_status TEXT, retirada_data TEXT, retirada_hora_inicio TEXT, retirada_hora_fim TEXT,
  retirada_local_nome TEXT, retirada_local_endereco TEXT,
  atualizado_em TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX IF NOT EXISTS ix_pedido_consulta_comprador ON pedido_consulta(comprador_id, pedido_criado);
