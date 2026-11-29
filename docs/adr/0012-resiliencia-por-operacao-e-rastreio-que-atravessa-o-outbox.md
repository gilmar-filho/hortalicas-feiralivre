# 0012. Resiliência por operação e rastreio que atravessa o outbox

## Status
Aceito

## Contexto

Até o D6 o núcleo chamava Produção e Entrega **sem nenhuma proteção**: sem
timeout, sem repetição e sem desistência. Três consequências concretas:

1. **Sem timeout, um serviço lento é pior que um serviço caído.** Um serviço
   que aceita a conexão e nunca responde prende a thread do núcleo
   indefinidamente. A thread presa não volta ao pool; com tráfego, o pool do
   Tomcat esvazia e o núcleo **para de responder inclusive nas rotas que não
   dependem de ninguém** — `/api/usuario`, `/api/faturamento`. Uma dependência
   doente derrubava o serviço inteiro.
2. **Sem retry, falha transitória virava falha de negócio.** A compensação da
   SAGA (ADR-0010) é o caso grave: ela roda justamente quando algo já deu
   errado, e desistir dela na primeira tentativa deixa estoque e vaga presos
   num pedido que não existe.
3. **Sem rastreio, um pedido que falhou não era investigável.** O pedido
   atravessa três serviços e, desde o D6, um broker; não havia nada que ligasse
   a linha de log de um ao do outro.

E havia um problema de observabilidade específico deste sistema: **o caminho
crítico atravessa um outbox**. A transação grava o evento, a requisição HTTP
responde, a thread volta ao pool, e só depois — segundos depois, em outra
thread, sem requisição nenhuma — um relê agendado publica no broker. Nenhum
mecanismo que propague contexto por thread local ou por cabeçalho de mensagem
sobrevive a essa travessia.

## Decisão

### 1. Timeout em toda chamada remota

`HttpRemoto` monta os dois clientes com `connect-timeout` de 2 s e
`read-timeout` de 3 s, configuráveis por variável de ambiente.

O timeout de leitura é **menor que a janela do breaker por construção**: o
breaker só conta uma falha depois que a chamada termina, então uma chamada sem
timeout nunca chegaria a abrir o circuito. Timeout primeiro, breaker depois.

### 2. Retry por OPERAÇÃO, nunca por serviço

Esta é a decisão central do D7, e ela não é configuração: é anotação método a
método, com justificativa no código.

| Operação | Retry | Por quê |
|---|---|---|
| `producao.produto` | **sim** | leitura; repetir é inofensivo |
| `entrega.verificarDisponibilidade` | **sim** | leitura |
| `producao.devolverEstoque` | **sim** | compensação, idempotente por exigência do ADR-0010 |
| `entrega.liberarAtendimento` | **sim** | compensação; `UPDATE ... WHERE status='ATIVA'` muda zero linhas na segunda vez |
| `producao.reservarEstoque` | **NÃO** | `ProducaoService.reservar` grava linha nova em `reserva_estoque` e baixa o lote a cada chamada |
| `entrega.reservarAtendimento` | **NÃO** | `ux_reserva_atendimento_ativa` é índice único parcial: a segunda tentativa viola restrição |

**A repetição mais perigosa é a por timeout**, e é ela que proíbe o retry nas
duas reservas: o serviço recebeu a requisição, executou, e apenas a resposta se
perdeu. Um retry ali transformaria uma resposta perdida em **estoque reservado
duas vezes, sem erro em lugar nenhum** — ou, na Entrega, num erro de banco que
a SAGA lê como falha e compensa, desfazendo uma reserva que estava correta.

Um retry seguro nessas duas exigiria que a reserva aceitasse uma **chave de
idempotência**. Isso é mudança de contrato nos dois serviços e fica fora deste
ADR, declarado como dívida.

### 3. Circuit breaker por serviço, contando só falha de serviço

Um breaker para `producao` e um para `entrega` — Produção doente não derruba a
Entrega. Janela de 10 chamadas, mínimo de 5, abre em 50% de falha, espera 10 s
e volta sozinho para half-open.

**A configuração mais importante do desafio é qual exceção conta como falha.**
Para isso as respostas de erro foram separadas **por tipo** em `ErroRemoto`:

| Resposta remota | Exceção | O breaker |
|---|---|---|
| 4xx — "estoque insuficiente", "janela cheia" | `ResponseStatusException` | **ignora** |
| 5xx, timeout, conexão derrubada | `FalhaDoServico`, `ResourceAccessException` | **conta** |

Se um 409 contasse como falha, **uma feira cheia abriria o circuito**: muitos
pedidos recebendo recusa de negócio derrubariam a Entrega justamente no dia de
maior movimento, inclusive para quem ainda tinha vaga. Um serviço vivo
respondendo "não" é o contrário de um serviço doente.

A separação é por **tipo de exceção**, e não por um predicado de falha, para
que ela fique visível no nome da exceção e na configuração — em vez de morar
num lambda que ninguém lê.

### 4. O breaker aberto não pode derrubar o health

`register-health-indicator=true` com
**`allow-health-indicator-to-fail=false`**. O healthcheck do Compose lê
`/actuator/health`; um 503 ali faria o Docker marcar como *unhealthy* — e
depois reiniciar — exatamente o container que estava se protegendo de um
vizinho doente. Com `false`, o indicador reporta `UNKNOWN`, aparece nos
detalhes e não muda o status agregado.

### 5. Rastreio: um id que viaja DENTRO do evento

O id de correlação entra pela borda (`X-Correlation-Id`, ou gerado),
vive no MDC do SLF4J — então **toda linha de log o carrega** sem ninguém
passá-lo de método em método — e atravessa cada fronteira:

```text
navegador ──X-Correlation-Id──▶ gateway ──▶ nucleo
                                              │  MDC: correlacao=abc
                          ┌───────────────────┤
                          │                   │
            cabecalho HTTP│                   │campo no PAYLOAD do evento
                          ▼                   ▼
                   producao / entrega     outbox_evento
                   MDC: correlacao=abc         │
                                               ▼  (commit; a requisicao acabou)
                                          rele agendado
                                               ▼
                                            rabbitmq
                                               ▼
                                          consumidor
                                      MDC: correlacao=abc  ◀── restaurado do evento
```

O ponto que define o desenho é o **campo no payload**. Entre o POST e a
projeção existem um commit, um relê agendado e um broker; ali não há thread nem
requisição de onde propagar contexto. O id dentro do evento é o único que
sobrevive, e é ele que liga a linha de log da projeção ao POST que criou o
pedido.

O valor recebido é **saneado** antes de entrar no MDC: ele vai para dentro de
linhas de log, e um id com quebra de linha permitiria a quem chama inventar uma
linha de log inteira. Um log em que não se confia é pior que nenhum log.

### 6. O que a configuração ensinou sobre o próprio projeto

A configuração de resiliência mora em `resiliencia.properties`, importado por
`application.properties` do main **e** do test. Não é organização: em Spring
Boot o `application.properties` de `src/test/resources` **substitui** o de
`src/main/resources`, não soma. Enquanto a configuração morava direto no main,
a suíte rodava com os *defaults* do Resilience4j (janela de 100 chamadas,
registrando toda exceção) — o breaker nunca abria nos testes e o 409 contava
como falha. Os testes provavam uma configuração que não existia.

E os tempos, nos testes, são encurtados pelos **mesmos ganchos de variável de
ambiente que o Compose usa**, não redefinindo as propriedades: num
`spring.config.import` quem ganha é o arquivo **importado**, não o importador.

## Alternativas consideradas

| Alternativa | Por que foi rejeitada |
|---|---|
| **Micrometer Tracing + OpenTelemetry/Brave** (traceId automático, spans, propagação por cabeçalho e por header AMQP) | É a resposta de mercado e a instrumentação é melhor que a nossa em tudo — menos no que este sistema precisa. O trace automático **morre no outbox**: a publicação acontece num relê agendado, sem a requisição de origem. Ficaríamos com dois rastros desconexos e a ilusão de ter rastreio ponta a ponta. Entra naturalmente quando houver um coletor para onde mandar spans; o id de correlação continua valendo ao lado dele, porque é ele que atravessa a fita de eventos. |
| **Retry em tudo, uniformemente** | Dobraria o estoque reservado em qualquer timeout da reserva. Uniformidade aqui é o defeito, não a virtude. |
| **Timeout sem breaker** | Resolve a thread presa e não resolve a carga: com a dependência fora, cada pedido ainda paga 3 s de espera e empilha requisições sobre um serviço que já caiu. |
| **Breaker sem separar 4xx de 5xx** | Foi medido num teste: doze recusas de negócio seguidas abriam o circuito. Inaceitável. |
| **Retry com chave de idempotência nas reservas** | É a solução certa para o problema certo, e é mudança de contrato nos dois serviços. Fica como dívida declarada. |

## Consequências

**Uma dependência doente deixou de derrubar o núcleo.** É o ganho principal, e
ele é estrutural: o pool de threads não esvazia mais por causa de um vizinho
lento.

**O erro que o usuário vê mudou em um caso.** Com o circuito aberto, a chamada
falha com `CallNotPermittedException` em vez de esperar o timeout — mais rápido
e com mensagem diferente. A tela mostra erro nos dois casos; o que muda é
quanto tempo ela demora para mostrar.

**O pedido pode falhar sem nunca ter saído pela rede**, quando o circuito está
aberto. É o comportamento desejado e precisa estar documentado, porque sem isso
ele parece bug: "o pedido falhou e não há requisição nenhuma no log do outro
serviço".

**A reserva continua sem retry, e isso é risco aceito.** Uma falha transitória
na reserva de estoque falha o pedido. A alternativa — repetir — é pior.

**Latência no pior caso cresceu.** Uma leitura com três tentativas e backoff
exponencial leva até ~3,7 s antes de desistir, contra uma tentativa antes.

**Os três serviços têm uma classe duplicada.** `Correlacao` e
`CorrelacaoFiltro` são idênticas nos três, de propósito: um módulo
compartilhado acoplaria o deploy dos três por 40 linhas, contra o que os
ADR-0003 e 0004 decidiram. A duplicação é o preço declarado dessa escolha, e
quando houver uma terceira classe nessa situação a decisão vale ser reaberta.

**Os contratos passaram a declarar o 500.** Os seis endpoints internos ganharam
`'500'` em `contracts/*.yaml` — um serviço que pode falhar precisa dizer como a
falha se parece, e sem isso o validador de contrato recusava os próprios testes
de falha.

## Como verificar

```bash
cd servicos/nucleo && mvn test -Dtest='ResilienciaIntegrationTest,CorrelacaoIntegrationTest'

# Com o Compose no ar: estado dos circuitos e eventos de transicao
curl -s localhost:8080/api/produtos -H 'X-Correlation-Id: teste-manual' -i | head -20
docker compose exec nucleo curl -s localhost:8081/actuator/circuitbreakers
docker compose exec nucleo curl -s localhost:8081/actuator/circuitbreakerevents

# O circuito abrindo de verdade (o roteiro do caos do D8 automatiza isto)
docker compose stop producao
for i in 1 2 3 4 5 6; do curl -s -o /dev/null -w '%{http_code} ' localhost:8080/api/pedidos \
  -H 'Content-Type: application/json' \
  -d '{"produtoId":1,"quantidade":1,"horarioRetiradaId":1,"dataRetirada":"2030-01-01","compradorId":1}'; done
docker compose exec nucleo curl -s localhost:8081/actuator/circuitbreakers   # producao: OPEN
docker compose logs nucleo | grep teste-manual                               # o id em toda linha
```
