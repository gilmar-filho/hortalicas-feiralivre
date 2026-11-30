# Roteiro do caos

Sete falhas injetadas de propósito, uma por vez, com o que se deve observar em
cada uma. É o jeito de verificar que os padrões dos desafios anteriores fazem
o que prometem — e é também o roteiro da apresentação final, que pede uma demo
com falha injetada.

```bash
docker compose up -d --wait
./scripts/caos.sh            # lista os cenários
./scripts/caos.sh c2         # roda um
./scripts/caos.sh todos      # roda os sete, em ordem
```

> **A regra deste documento:** cada cenário diz o que esperar **antes** de
> agir. Um roteiro que só mostra o resultado não permite notar quando o
> resultado está errado — e o script imprime a expectativa na tela pelo mesmo
> motivo.

| # | Falha injetada | O padrão que responde | Veio de |
|---|---|---|---|
| C1 | o broker cai | outbox transacional | D4 · D6 |
| C2 | a Produção cai | circuit breaker | D7 |
| C3 | a Produção congela | timeout | D7 |
| C4 | a projeção corrompe | replay a partir da fita | D6 |
| C5 | investigar um pedido | id de correlação | D7 |
| C6 | a projeção está atrasada e não dá tempo de investigar | feature flag | D8 |
| C7 | um passo da transação falha | compensação da SAGA | D5 |

---

## C1 — O broker cai: o pedido continua, a leitura atrasa

```bash
docker compose stop rabbitmq
```

**O que esperar:**

- `POST /api/pedidos` responde **200**. A escrita não depende do broker: o
  evento é gravado no outbox, na mesma transação do pedido.
- O pedido **não aparece** em `GET /api/consultas/pedidos` enquanto o broker
  estiver fora. A tela de pedidos fica **velha, não vazia** — e não mostra erro.
- No log do núcleo, o relê registra a falha de publicação a cada segundo, e a
  coluna `tentativas` do `outbox_evento` cresce.

**Ao religar**, o relê publica o acumulado e a projeção se atualiza sozinha,
sem ninguém reprocessar nada à mão.

**Por que isso importa:** antes do outbox, publicar depois do commit deixaria
eventos perdidos para sempre numa queda entre as duas operações. O preço é a
consistência eventual, e ela está declarada no ADR-0011.

---

## C2 — A Produção cai: o circuito abre e o núcleo não morre

```bash
docker compose stop producao
# seis pedidos
docker compose exec nucleo curl -s localhost:8081/actuator/circuitbreakers
docker compose exec nucleo curl -s localhost:8081/actuator/health
```

**O que esperar:**

- Os primeiros pedidos falham **depois do timeout**; a partir de cinco falhas
  na janela, o circuito `producao` vai para **OPEN**.
- Com o circuito aberto, as chamadas falham **na hora**, sem sair pela rede. É
  normal e esperado que **não haja requisição nenhuma** no log da Produção
  nesse momento — sem essa explicação, parece bug.
- `/actuator/health` do núcleo continua **UP**. Esse é o ponto mais fácil de
  errar: com `allow-health-indicator-to-fail` no padrão, um circuito aberto
  derrubaria o health, o Docker marcaria o container como *unhealthy* e
  reiniciaria exatamente quem estava se protegendo.
- `GET /api/usuario/atual` continua **200**. Uma dependência doente não derruba
  as rotas que não dependem dela — era justamente o que acontecia antes do D7,
  quando o pool de threads esvaziava.

**Depois de ~10 s** o circuito vai para `HALF_OPEN`, e fecha nas duas primeiras
chamadas bem-sucedidas. O script espera isso acontecer e **imprime a transição**
antes de seguir — não por capricho: um circuito meio-aberto recusa chamada na
hora, então o cenário seguinte falharia por causa da falha anterior. Foi
exatamente o que aconteceu na primeira execução de verdade deste roteiro (ver
o fim desta página).

---

## C3 — A Produção congela: o timeout desiste

```bash
docker compose pause producao
```

`pause` é diferente de `stop`, e a diferença é o cenário: com o container
pausado a **conexão é aceita** e ninguém responde. É o caso em que, sem
timeout, a thread do núcleo ficaria presa para sempre.

**O que esperar:**

- O pedido falha em poucos segundos em vez de nunca terminar.
- O tempo total é o timeout de leitura **multiplicado pelas tentativas da
  operação** — as leituras repetem até três vezes, as reservas nenhuma. Com
  3 s de leitura, medido: **7 s**. Quem esperar "3 s" vai achar que está
  quebrado; é por isso que o número não está no título.

```bash
docker compose unpause producao
```

---

## C4 — A projeção corrompe: o replay reconstrói da fita

```bash
docker compose exec nucleo curl -fsS -X POST \
  http://localhost:8081/interno/projecoes/pedidos/replay
```

**O que esperar:**

- A resposta diz quantos eventos havia na fita, quantos foram aplicados e
  quantos pedidos ficaram visíveis.
- O número de pedidos **antes e depois** é o mesmo. A projeção é descartável; a
  fita (`evento_recebido`) é a verdade da leitura.
- O replay **não é alcançável de fora**: `POST` no mesmo caminho pelo gateway
  responde **404**, porque `/interno` não é roteado. Reconstruir projeção é
  ação de operação.

Rodar o replay duas vezes dá o mesmo resultado — ele só lê a fita.

---

## C5 — O rastro: um id de correlação nos três serviços

```bash
curl -s -o /dev/null -X POST localhost:8080/api/pedidos \
  -H 'Content-Type: application/json' \
  -H 'X-Correlation-Id: meu-rastro' \
  -d '{"produtoId":1,"quantidade":1,"horarioRetiradaId":1,"dataRetirada":"2030-01-05","compradorId":1}'

docker compose logs nucleo   | grep meu-rastro
docker compose logs producao | grep meu-rastro
docker compose logs entrega  | grep meu-rastro
```

**O que esperar:**

- O id aparece no log dos **três** serviços. Em Produção e Entrega ele chegou
  por cabeçalho HTTP, e a linha que o carrega é o **log de acesso** do
  `CorrelacaoFiltro`: um `MÉTODO /caminho -> status em Nms` por requisição.
  Essa linha existe por causa deste cenário — sem ela o rastro existia no MDC
  dos dois serviços e **não aparecia em log nenhum**, porque nada no caminho
  do pedido logava ali (ver o fim desta página).
- E aparece na linha da **projeção**, que roda segundos depois, em outra
  thread, sem requisição nenhuma — ali ele chegou **dentro do payload do
  evento**. Essa última linha é a que prova que o rastro atravessou o outbox e
  o broker; é por isso que o id não é um `traceId` automático.

---

## C6 — A flag de emergência

```bash
curl -s localhost:8080/api/configuracao
FLAG_LEITURA_PELA_PROJECAO=false docker compose up -d --force-recreate nucleo
```

**O que esperar:**

- `/api/configuracao` passa a responder `leituraPelaProjecao: false`.
- A tela de pedidos volta a **compor no navegador** — duas requisições, o
  caminho de antes do D6 — e deixa de depender do broker e da projeção.

**Para que serve:** o dia em que a projeção estiver atrasada ou corrompida e
ninguém tiver tempo de investigar. Vira a chave, a tela volta a funcionar, e o
conserto da projeção passa a ser trabalho de quando der — não de agora.

A flag vem do **servidor**, não do build do frontend. Se estivesse compilada no
JavaScript, virá-la exigiria rebuild e deploy novo.

O script **não** automatiza virar a flag, de propósito: isso é decisão de
gente.

---

## C7 — A SAGA compensa

A janela semeada tem capacidade para 3 compradores. O quarto recebe **409**.

**O que esperar:**

- O pedido recusado devolve 409 com "Janela de retirada cheia".
- O estoque que já havia sido reservado **volta ao lote**. Nenhum lote fica
  preso a um pedido que não existe.
- Nenhum pedido pela metade é persistido.

O script **conta** em vez de narrar: soma os 200 e os 409, e confere
`estoque_depois == estoque_antes - aceitos`. Se não houver nenhum 409 ele diz
em voz alta que **o cenário não provou nada**, em vez de afirmar que a
compensação rodou. E ele fecha o circuito antes de começar — senão a recusa
vem do circuit breaker do D7, não da SAGA do D5, e os dois se parecem na tela.

É a SAGA orquestrada do D5: o estoque é reservado antes da vaga, e quando a
vaga falha o orquestrador desfaz a reserva. As compensações são idempotentes, e
é isso que permite que elas tenham retry (D7).

---

## Troubleshooting

| Sintoma | Causa provável |
|---|---|
| `./scripts/caos.sh` diz que o Compose não subiu | Docker Desktop desligado, ou a porta 8080 ocupada |
| C1/C5 não mostram linha nenhuma de log | `docker compose logs` traz poucas linhas; aumente o `--tail` |
| C7 devolve **400** em vez de 409 | a data não caiu no dia da janela (sábado). O script calcula; à mão, confira `GET /api/retiradas/ocorrencias?vendedorId=1` |
| C2 não abre o circuito | menos de 5 chamadas na janela, ou as respostas foram 4xx — o breaker **ignora** 4xx de propósito (ADR-0012) |
| C7 devolve **500** em tudo e nenhum 409 | o circuito ficou aberto de um cenário anterior: a chamada é recusada antes de sair. Rodar `c7` sozinho resolve; o script fecha o circuito primeiro justamente por isso |
| O estado do circuito sai `DESCONHECIDO` | o formato do `/actuator/circuitbreakers` mudou; o script imprime o JSON cru para você ler |

**Para zerar tudo e começar de novo:**

```bash
docker compose down -v && docker compose up -d --wait
```

---

## O que a primeira execução de verdade encontrou

Este roteiro passou no `bash -n` e foi escrito lendo o código. Na primeira vez
que rodou **contra o Compose no ar**, achou três defeitos — e isso é o
argumento inteiro a favor de rodar a demo antes de gravá-la, porque nos três o
script terminou com **exit 0**, dizendo que tudo tinha dado certo.

**1. O C2 lia o circuito errado, e imprimia `CLOSED` com o circuito aberto.**
A resposta do `/actuator/circuitbreakers` traz todos os circuitos num objeto
só, em ordem alfabética — `entrega` antes de `producao`. O `grep` por `"state"`
pegava o primeiro, então perguntar pela Produção devolvia o estado da Entrega.
O cenário narrava o **contrário** do que havia acontecido. Hoje a leitura
recorta o objeto daquele circuito antes de ler, e não existe mais nenhum
atalho que devolva "algum" estado.

**2. O C7 nunca exercitou a SAGA.** As falhas do C2 e do C3 deixavam o circuito
meio-aberto, e o C7 vinha em seguida: as cinco tentativas eram recusadas pelo
circuit breaker antes de sair pela rede, davam cinco HTTP 500, e o script
anunciava "o primeiro 409 acima é a SAGA recusando E compensando" — não havia
409 nenhum. O estoque antes e depois era igual, o que o script lia como
"o estoque voltou", quando na verdade nada tinha sido reservado. **Dois
cenários que não falham podem envenenar o terceiro**, e essa é a diferença
entre rodar um cenário e rodar o roteiro.

**3. O rastreio do D7 existia e não era demonstrável.** O C5 procurava o id de
correlação no log dos três serviços e achava só no núcleo. Não era bug do
rastreio: Produção e Entrega recebiam o id no cabeçalho e punham no MDC
corretamente — só não escreviam **log nenhum** no caminho do pedido, e MDC sem
linha de log é invisível. Um rastro que não se acha é igual a não ter rastro, e
a rubrica pede "correlation-id em todo log". O conserto foi no código, não no
roteiro: o `CorrelacaoFiltro` passou a registrar uma linha por requisição.

O que os três têm em comum: **nenhum teste automatizado podia tê-los achado**.
O primeiro e o segundo são defeitos do próprio roteiro, que não roda no CI. O
terceiro não era comportamento errado — era uma linha de log que não existia, e
não há teste que reprove por ausência de observabilidade. Só rodar encontra
isso.
