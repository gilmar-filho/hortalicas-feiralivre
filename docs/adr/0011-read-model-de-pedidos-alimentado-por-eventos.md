# 0011. Read model de pedidos alimentado por eventos (CQRS)

## Status
Aceito

## Contexto

A tela "Meus pedidos" precisa, em uma linha, de informação que mora em três
bancos diferentes: o pedido, a fatura e o nome do comprador estão no núcleo; o
nome do produto está na Produção; o local, a janela e a data da retirada estão
na Entrega.

Até o D5 isso era resolvido por **composição no cliente**. O navegador fazia
duas requisições — `GET /api/pedidos` no núcleo e
`GET /api/retiradas/reservas?pedidoIds=…` na Entrega — e juntava as duas por
`pedidoId` em JavaScript (a função `comRetirada` em `frontend/src/main.jsx`).
A tela repete esse par a cada três segundos, por polling.

Três problemas, em ordem de gravidade:

1. **A leitura acopla os serviços.** Entrega fora do ar não deixava a tela sem
   a janela de retirada: deixava a tela **sem pedido nenhum**, porque a
   primeira resposta já tinha sido descartada quando a segunda falhou.
2. **O custo da leitura cresce com o número de contextos.** Mostrar o lote de
   origem na mesma linha exigiria uma terceira requisição e um terceiro join
   no navegador — e é justamente o que `comLotes` faz hoje nas faturas.
3. **Quem decide o formato da tela é o navegador.** A regra de como montar a
   linha ficou escrita em JavaScript, fora de qualquer teste de backend.

O D6 pede um read model alimentado por eventos, com projeção e replay. O
ADR-0010 já tinha antecipado este encaixe: *"o D6 poderá publicar eventos e
alimentar projeções sem transformar esta SAGA em uma coreografia"*.

## Decisão

Criamos **um read model de pedidos no núcleo**, na tabela `pedido_consulta`,
alimentado **exclusivamente por eventos** e servido por um endpoint próprio,
`GET /api/consultas/pedidos`.

### A separação dos dois lados

| | Escrita | Leitura |
|---|---|---|
| Caminho | `POST /api/pedidos` → SAGA do D5 | `GET /api/consultas/pedidos` |
| Fonte | `pedido`, `item_pedido`, `fatura` | `pedido_consulta` |
| Garantia | forte, transacional | eventual |
| Chamadas remotas | Produção e Entrega por HTTP | nenhuma |
| Consultas por tela | 2 (núcleo + Entrega) | 1 |

A restrição que faz disto um read model e não um cache: **nada no pacote
`consulta` lê as tabelas de escrita nem chama outro serviço**. Se pudesse
consultar a origem, um teste que apagasse a projeção continuaria passando — e
é exatamente esse teste que existe (`replayReconstroiAProjecaoInteiraDaFita`).

### Os cinco eventos e seus dois publicadores

Uma fila, `nucleo.projecao-pedidos`, com cinco bindings na exchange
`feira.eventos` que já existia desde o D4:

| Evento | Quem publica | O que leva para a projeção |
|---|---|---|
| `PedidoCriado` | núcleo | pedido, item, fatura, nome do produto, nome do comprador |
| `PedidoStatusAlterado` | núcleo | status do pedido e da fatura |
| `AtendimentoReservado` | Entrega | local, endereço, janela e data da retirada |
| `AtendimentoLiberado` | Entrega | retirada passou a LIBERADA |
| `RetiradaConfirmada` | Entrega | retirada passou a RETIRADA (já existia no D4) |

Uma fila só, e não uma por chave: a projeção é uma. Cada mensagem é processada
em uma transação própria.

**O núcleo ganhou o seu próprio outbox transacional**, gêmeo do da Entrega. O
`PedidoCriado` é gravado na **mesma transação** do pedido, do item e da fatura.
Não é detalhe de implementação: se o evento saísse depois do commit, uma queda
entre os dois deixaria a projeção sem um pedido que existe, e nada no sistema
voltaria para consertar.

**O payload carrega os nomes, não só os ids.** Carregar `produtoId` em vez de
`"produtos": "Alface crespa"` economizaria bytes e obrigaria a projeção a
consultar a Produção na hora da leitura — que é o custo que o read model existe
para remover.

### Como a ordem de chegada deixou de importar

Este é o ponto que custou mais pensamento. Na SAGA do D5, a Entrega reserva o
atendimento **antes** de o núcleo gravar o pedido. Logo `AtendimentoReservado`
é publicado **antes** de `PedidoCriado` — e o broker não promete ordem entre
chaves de roteamento diferentes nem na mesma fila.

Em vez de impor ordem (buffer de eventos fora de ordem, ou um passo extra na
SAGA), a projeção foi feita **indiferente à ordem**:

- cada evento é um **UPSERT que escreve só as suas próprias colunas**;
- a linha pode existir **parcial**;
- a coluna `pedido_criado` marca que o `PedidoCriado` chegou, e a consulta
  filtra por ela.

Três consequências que caem de graça dessa escolha:

1. Qualquer ordem de chegada produz a mesma linha. Há teste que afirma isso com
   os dois eventos em ordem invertida.
2. Uma **SAGA compensada** — reservou o atendimento e nunca criou o pedido —
   deixa uma linha parcial que a consulta não mostra, sem precisar de evento de
   compensação na projeção.
3. Um evento que chega antes do seu par não é perdido nem rejeitado: ele espera
   na linha.

### A fita de eventos e o replay

A tabela `evento_recebido` guarda o payload de todo evento **aceito**, na ordem
de chegada. Ela faz dois trabalhos de propósito, porque são a mesma informação:

- a chave única de `evento_id` é a **idempotência do consumidor** (o broker
  entrega at-least-once; a duplicata entra e não reaplica) — gravada na mesma
  transação do efeito, como no D4;
- a mesma tabela é a **fita de onde o replay reconstrói a projeção do zero**.

`POST /interno/projecoes/pedidos/replay` apaga `pedido_consulta` e reaplica a
fita inteira. O replay **não escreve na fita**, só aplica efeitos — se
escrevesse, a segunda reconstrução não teria o que reconstruir, e há teste
preso nisso.

O replay fica atrás de `/interno`, que o gateway responde 404: reconstruir
projeção é ação de operação, não de usuário.

### O que resolve na prática

- **Coluna nova na tela não precisa de migração de dados**: acrescenta-se a
  coluna, ajusta-se o aplicador e roda-se o replay.
- **Projeção corrompida tem conserto conhecido e barato**, em vez de virar
  investigação.
- **A fita é a fonte de verdade da leitura**, e a projeção é descartável.

## Alternativas consideradas

| Alternativa | Por que foi rejeitada |
|---|---|
| **API Composition no backend** (o núcleo chama Produção e Entrega e monta a linha) | Move o join do navegador para o servidor e não resolve o acoplamento: Entrega fora do ar continua derrubando a lista inteira. Trocaria duas requisições do navegador por duas da rede interna. |
| **Event Sourcing completo** (o pedido deixa de ter estado e passa a ser a soma dos seus eventos) | É a evolução natural desta fita, e foi deixada fora de propósito: exigiria reescrever a SAGA do D5, que é o que garante a transação distribuída. O D6 pede read model e replay, e a fita já entrega os dois. |
| **Projeção escrita na mesma transação do pedido** (sem passar pelo broker) | Seria mais simples e não seria CQRS: a janela de retirada mora em outro serviço, e nenhuma transação do núcleo a alcança. |
| **Cache com invalidação por TTL** | Esconde o problema por alguns segundos e devolve dado velho sem saber que é velho. A projeção sabe de onde veio cada campo. |

## Consequências

**A leitura passou a ser eventual, e isso é visível.** Entre o commit do pedido
e a linha aparecer na projeção existe o intervalo do relê (1 segundo por
padrão). A tela já faz polling de 3 segundos, então o atraso não é percebido —
mas ele existe, e um usuário que recarregasse a página no mesmo instante do
POST poderia não ver o pedido que acabou de criar. O caminho de escrita continua
devolvendo o pedido na resposta do `POST`, que é o que a tela usa para
confirmar.

**Broker fora do ar para a projeção, não o pedido.** Pedidos continuam sendo
criados com o RabbitMQ caído (o outbox garante isso), mas a tela de pedidos
para de receber linhas novas até o broker voltar. É uma degradação diferente da
anterior — antes a tela quebrava com a Entrega fora; agora ela fica velha com o
broker fora, e nunca vazia.

**Sobram linhas parciais no banco.** SAGAs compensadas deixam linhas com
`pedido_criado = 0` que ninguém vê e nada apaga. São poucas e baratas; uma
limpeza periódica pode entrar depois, e o replay a partir da fita as recria do
jeito que estavam — porque elas são a verdade do que aconteceu.

**A assimetria com as faturas é deliberada.** A tela do vendedor continua
compondo no navegador (`comRetirada` + `comLotes`). O D6 pede uma projeção, e a
escolhida foi a tela com o problema maior: a do comprador, que repetia duas
chamadas a cada três segundos. A segunda projeção, se vier, segue este ADR.

**O núcleo passou a depender do RabbitMQ para subir** (`depends_on` no
Compose), o que ele não fazia antes. Cinco containers continuam sendo cinco.

**O custo de um evento novo subiu.** Acrescentar um tipo de evento agora exige
chave de roteamento declarada, binding na fila da projeção e um caso no
aplicador — e o relê **falha de propósito** quando encontra um tipo sem chave
declarada, em vez de publicar na chave de outro evento. Esse último ponto tem
teste próprio porque a regressão é invisível: os eventos saem, nenhum erro
aparece, e um deles chega na fila errada.

## Como verificar

```bash
# Testes do read model, do outbox do núcleo e do replay
cd servicos/nucleo && mvn test -Dtest='ProjecaoPedidoIntegrationTest,PedidoOutboxIntegrationTest'

# Testes dos eventos publicados pela Entrega e do roteamento por tipo
cd servicos/entrega && mvn test -Dtest='AtendimentoReservadoOutboxTest,OutboxRelayIntegrationTest'

# Com o Compose no ar: reconstruir a projeção a partir da fita
docker compose exec nucleo curl -fsS -X POST http://localhost:8081/interno/projecoes/pedidos/replay
```
