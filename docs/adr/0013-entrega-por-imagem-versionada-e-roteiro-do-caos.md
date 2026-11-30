# 0013. Entrega por imagem versionada, segredos por contrato e roteiro do caos

## Status
Aceito

## Contexto

Até o D7 o sistema só subia de um jeito: `docker compose up --build`, na
máquina de quem estava desenvolvendo. Isso tem três problemas que só aparecem
quando alguém de fora tenta subir.

1. **O que sobe depende do que está no disco.** `--build` compila o código da
   árvore local. Duas pessoas em commits diferentes sobem sistemas diferentes
   com o mesmo comando, e nenhuma das duas sabe.
2. **A configuração de desenvolvimento é a única que existe.** O mesmo arquivo
   semeia dados de demonstração, publica a porta do painel do RabbitMQ e usa
   `guest/guest`. Não há nada que separe "a minha máquina" de "um ambiente de
   verdade".
3. **Não havia como verificar as promessas dos desafios anteriores.** Outbox,
   circuit breaker, replay, compensação — tudo tem teste automatizado, e nenhum
   deles responde "o que acontece quando o broker cai às seis da manhã".

A restrição de implantação da disciplina é específica: onde quiser, desde que
**gratuito e sem cartão de crédito**.

## Decisão

### 1. A unidade de entrega é a imagem publicada, não o código

`.github/workflows/release.yml` constrói as quatro imagens (núcleo, Produção,
Entrega e gateway) e publica no **ghcr.io** — gratuito para repositório
público, sem cartão, e autenticado pelo `GITHUB_TOKEN` do próprio workflow.
**Nenhum segredo precisa ser criado para isso funcionar**, o que importa num
trabalho de equipe em que ninguém quer ser o dono de um token.

Duas tags por imagem, e a diferença entre elas é a diferença entre
reprodutível e conveniente:

| Tag | Serve para |
|---|---|
| `:<sha-do-commit>` | **imutável.** É o que um deploy reprodutível de verdade fixa |
| `:latest` | conveniência de quem só quer subir a última |

`compose.prod.yaml` **baixa** essas imagens e não tem nenhuma seção `build` —
há um portão no CI que falha se alguém acrescentar uma.

**Não há servidor.** O artefato entregue é a imagem versionada mais um arquivo
Compose que a sobe em qualquer máquina com Docker, em um comando. Subir isso
numa máquina na nuvem é trabalho de infraestrutura, não de arquitetura, e
nenhuma camada gratuita sem cartão hospeda cinco containers com um broker. Esta
é a parte do D8 que o projeto **não** faz, e é melhor declarar do que fingir.

### 2. O arquivo de produção difere do de desenvolvimento por decisões, não por capricho

| | `compose.yaml` | `compose.prod.yaml` |
|---|---|---|
| imagens | constrói localmente | baixa do ghcr.io, por versão |
| seeds | obrigatórios **e** de demonstração | só os obrigatórios |
| RabbitMQ | `rabbitmq:4-management`, porta 15672 publicada | `rabbitmq:4`, nada publicado |
| credenciais do broker | `guest/guest` (padrão) | obrigatórias, vindas do `.env` |
| portas publicadas | gateway e painel | só o gateway |
| `restart` | nenhum | `unless-stopped` |

### 3. Segredos: o `.env.example` é contrato, e a falta falha na hora

O `.env` está no `.gitignore`. O `.env.example` lista as chaves **sem valor
nenhum** — ele diz o que precisa existir, não o que vale.

As duas variáveis obrigatórias são declaradas no Compose como
`${VARIAVEL:?mensagem}`. Subir sem elas **falha imediatamente**, nomeando a
variável que falta. A alternativa — um valor padrão — faria produção subir com
`guest/guest` e ninguém perceberia; um padrão inseguro é pior que um erro,
porque o erro é lido e o padrão não.

**O CI tem um portão**, porque "nenhum segredo versionado" só vale se algo
quebrar quando a regra for violada:

- falha se um `.env`, `.env.local`, `.env.prod` ou `.env.production` for
  versionado;
- falha se o `.env.example` tiver qualquer valor preenchido;
- falha se aparecer padrão de credencial (chave AWS, chave privada PEM, token
  do GitHub) em arquivo versionado;
- falha se o `compose.prod.yaml` não for válido, ou se ganhar um `build:`.

### 4. Dois defeitos de segurança que este trabalho encontrou

Nenhum dos dois era o objetivo do D8. Os dois apareceram por olhar o sistema
com a pergunta "o que disso não pode ir para produção?".

**O seed criava um usuário de senha conhecida.** `data.sql` do núcleo misturava
duas coisas diferentes: a linha de `pedido_sequencia`, sem a qual o primeiro
pedido não tem de onde tirar um id, e um usuário de demonstração — que nasce
com o `DEFAULT '123456'` declarado no schema. Em produção, um usuário com senha
conhecida é porta aberta.

O seed foi partido em `data.sql` (obrigatório) e `data-demo.sql`
(demonstração), nos três serviços, e `SEED_LOCATIONS` escolhe o conjunto.
Detalhe que custou uma execução: um script SQL **com apenas comentários é um
script vazio** para o Spring, que levanta `'script' must not be null or empty`
e o serviço não sobe. Por isso o `data.sql` dos dois serviços sem seed
obrigatório tem um `PRAGMA` — inofensivo, idempotente, e presente de propósito.

**A API devolvia a senha em texto puro.** `UsuarioRepository.buscar` fazia
`SELECT *`, e a coluna `senha` ia junto. Esse método é a resposta de
`GET /api/usuario/atual` e de `POST /api/usuario`: qualquer um que soubesse um
id recebia a senha. Hoje as colunas são nomeadas, com teste prendendo isso — e
o teste vale também para a coluna sensível que alguém acrescente ao schema
amanhã, que com o asterisco vazaria de graça.

### 5. Uma feature flag que é chave de emergência, não interruptor de produto

`flags.leitura-pela-projecao` desliga o read model do D6: em `false`, a tela de
pedidos volta a compor no navegador — duas requisições, o caminho que
funcionava antes do D6 e que **não depende do broker nem da projeção**.

Duas decisões dentro dela:

**O valor vem do servidor** (`GET /api/configuracao`), não de uma variável
embutida no build do frontend. O gateway serve um bundle estático; uma flag
compilada no JavaScript exigiria rebuild e deploy novo para ser virada — que é
exatamente o que não se tem no momento em que a flag é necessária.

**Sem a flag, a tela usa o caminho antigo.** Enquanto a resposta de
`/api/configuracao` não chegou, ou se ela falhar, o frontend compõe no
navegador. O padrão de falha é o caminho que funciona nos dois mundos, em vez
de uma tela vazia.

Ela não é um interruptor de produto: é a saída para o dia em que a projeção
estiver atrasada ou corrompida e ninguém tiver tempo de investigar. Vira a
chave, a tela volta, e o conserto da projeção passa a ser trabalho de quando
der.

### 6. O roteiro do caos imprime a expectativa antes de agir

`docs/roteiro-do-caos.md` e `scripts/caos.sh`: sete falhas injetadas, uma por
vez. C1 o broker cai, C2 a Produção cai, C3 a Produção congela, C4 a projeção
corrompe, C5 investigar um pedido pelo id de correlação, C6 a flag de
emergência, C7 a SAGA compensa.

A regra do roteiro: **cada cenário diz o que esperar antes de executar.** Um
roteiro que só mostra o resultado não permite notar quando o resultado está
errado — e é assim que uma demo passa com o sistema quebrado.

Decisões de implementação do script:

- **Sem `jq` e sem nada além de `docker` e `curl`**, que o projeto já exige. A
  máquina do laboratório não tem o que a nossa tem.
- Quando a leitura do estado do circuito falha, o script **imprime o JSON cru**
  em vez de devolver vazio. Roteiro que mente é pior que roteiro que não roda.
- O script calcula a data da próxima janela de retirada (sábado), porque com
  uma data qualquer o cenário falharia com 400 — por motivo errado.
- **Virar a feature flag não é automatizado**, de propósito: isso é decisão de
  gente.
- **Cada cenário devolve o sistema a um estado limpo antes do seguinte.** Em
  particular, o circuito volta a `CLOSED` entre cenários: um circuito
  meio-aberto recusa chamada na hora, e o cenário seguinte falharia pela falha
  anterior. Isso não foi previsto — foi aprendido rodando (ver abaixo).

### 7. O roteiro foi rodado, e achou três defeitos

Esta seção existe porque a decisão 6 não basta. Um roteiro escrito lendo o
código e aprovado pelo `bash -n` passou **com exit 0** nas três vezes em que
mentiu:

1. **A leitura do estado do circuito pegava o circuito errado** — o
   `/actuator/circuitbreakers` devolve todos num objeto só, em ordem
   alfabética, e o `grep` pegava o primeiro: perguntar pela Produção devolvia
   o estado da Entrega. O C2 imprimia `CLOSED` com o circuito aberto.
2. **O C7 nunca exercitou a SAGA** — as falhas do C2 e do C3 deixavam o
   circuito meio-aberto, as cinco tentativas eram recusadas antes de sair pela
   rede, e o script anunciava um 409 que não existia. Dois cenários que não
   falham podem envenenar o terceiro.
3. **O rastreio do D7 existia e não era demonstrável** — Produção e Entrega
   recebiam o id no cabeçalho e punham no MDC, mas não escreviam log nenhum no
   caminho do pedido. MDC sem linha de log é invisível. Este foi consertado no
   código: o `CorrelacaoFiltro` passou a registrar uma linha por requisição.

**Nenhum teste automatizado podia ter achado os três.** Os dois primeiros são
do roteiro, que não roda no CI por depender de parar e pausar containers; o
terceiro não era comportamento errado, era uma linha de log que não existia — e
não há teste que reprove por ausência de observabilidade. É o argumento a favor
de rodar a demo antes de gravá-la, e está escrito aqui para que a próxima
pessoa não confunda "o script roda" com "o sistema faz o que o script diz".

## O que este ADR não resolve, e é dívida declarada

**A senha é guardada e comparada em texto puro.** `UsuarioRepository.autenticar`
faz `WHERE email=? AND senha=?`. Isso é mais grave do que os dois defeitos
consertados aqui, e não foi tocado de propósito: hash de senha muda o fluxo de
login, invalida o usuário semeado, quebra o teste ponta a ponta e pertence ao
tema de segurança (OWASP API Top 10, JWT/OIDC) e não à entrega. Fica escrito
para que ninguém leia "dois defeitos de segurança consertados" e conclua que a
autenticação está em ordem. **Ela não está.**

**Não há implantação em servidor.** Ver a decisão 1.

**O quality gate do SonarCloud reprova por razão estrutural.** A `main` está
vazia — nenhum dos oito PRs foi mesclado — então o Sonar enxerga **o projeto
inteiro como código novo** em todo PR, e o gate de "código novo" julga quatro
anos de dívida de uma vez. Cinco apontamentos foram consertados no D7; os
quatro restantes exigem mudança de comportamento (um deles é uma rota com uma
variável de template que ninguém usa). O conserto de verdade é **mesclar a
main**, e isso é decisão da equipe.

## Consequências

**Subir o sistema deixou de depender do disco de quem sobe.** Com
`VERSAO=<sha>` fixado, duas pessoas sobem exatamente o mesmo sistema.

**Produção não tem dados de exemplo**, o que significa que ela sobe com o
catálogo vazio. É o correto e é diferente do que a demonstração mostra — quem
for apresentar usa o `compose.yaml`, não o de produção.

**O `compose.prod.yaml` não sobe sem `.env`.** De propósito, e a mensagem de
erro diz qual variável falta.

**O roteiro do caos é código que ninguém testa.** Ele não roda no CI (depende
de parar e pausar containers) e vai apodrecer se as rotas mudarem. O preço é
aceito: o valor dele é na hora da demonstração e do incidente. Mas a frase
original desta nota dizia que "um roteiro que quebrou é visivelmente quebrado",
e a primeira execução de verdade derrubou isso: ele **não** quebra
visivelmente. Ele termina com exit 0 e narra o contrário do que aconteceu —
exatamente o modo de falha que o roteiro existe para impedir, acontecendo no
roteiro. A defesa que sobrou é a que a decisão 6 já tinha escolhido: imprimir a
expectativa antes de agir, e **contar em vez de narrar** onde dá para contar.

**A duplicação das classes de correlação passou a ser declarada no Sonar**
(`sonar.cpd.exclusions`), em vez de deixar o gate vermelho por um motivo que a
equipe já decidiu. Gate que fica vermelho por razão conhecida ensina a ignorar
o gate.

## Como verificar

```bash
# O portao de segredos e a validade do compose de producao (o que o CI roda)
git ls-files | grep -E '(^|/)\.env$' && echo "FALHOU"
grep -nE '^[A-Z_]+=.+' .env.example && echo "FALHOU"
RABBITMQ_USUARIO=x RABBITMQ_SENHA=y docker compose -f compose.prod.yaml config | grep -c 'image: ghcr.io'

# A flag e o vazamento de senha
cd servicos/nucleo && mvn test -Dtest=OperacaoIntegrationTest

# O roteiro do caos, com o Compose no ar
docker compose up -d --wait
./scripts/caos.sh todos
```
