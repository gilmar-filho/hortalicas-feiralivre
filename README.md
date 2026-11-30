# Repositório do Projeto - Hortaliças Feira Livre

Este repositório contém o código-fonte e a documentação do projeto desenvolvido para a disciplina **GCC267 - Sistemas de Informação** da Universidade Federal de Lavras (UFLA). O objetivo é construir um sistema distribuído a partir da quebra de um monólito modular, aplicando conceitos de arquitetura de microsserviços, SAGA, CI/CD e resiliência.

## 📋 Visão do Produto

O sistema visa resolver o problema de rastreabilidade e gestão de validade de lotes para pequenos produtores de alimentos perecíveis de ciclo curto, estruturado em contextos delimitados independentes.

📖 **Para entender em detalhes o problema, o público-alvo e a transação principal (Nossa SAGA), acesse o documento completo:**

👉 [Visão do Produto](docs/visao-produto.md)

## 📐 Decisões Arquiteturais (ADRs)

Todas as decisões técnicas com impacto entre os contextos do sistema são documentadas formalmente para manter o histórico claro para toda a equipe.

📖 **Para ler nossas decisões e convenções arquiteturais, acesse:**

👉 [Registro de Decisões (ADRs)](docs/adr/0000-registro-de-decisoes.md)

## ⚙️ Tecnologias Utilizadas

O projeto adota práticas de **CI/CD em monorepo**, garantindo que o código na branch `main` esteja sempre testado e funcional.

- **GitHub Actions:** CI automatizado (Build, testes por serviço, ponta a ponta e Lint).
- **Docker & Docker Compose:** cinco containers — gateway nginx, núcleo, Produção, Entrega e RabbitMQ — sobem com um único comando.
- **Banco de dados:** um arquivo SQLite por serviço (*Database per Service*).
- **Contratos:** OpenAPI 3.0.3 contract-first em [`contracts/`](contracts/), testados nos dois lados.
- **Mensageria:** RabbitMQ com outbox transacional e consumidor idempotente (D4).
- **CQRS:** read model de pedidos alimentado por cinco eventos, com fita de
  eventos e replay (D6).
- **Resiliência:** timeout, retry por operação e circuit breaker por serviço,
  com Resilience4j (D7).
- **Rastreio:** id de correlação em toda linha de log dos três serviços, que
  atravessa o outbox dentro do payload do evento (D7).
- **Entrega:** imagens versionadas no GHCR, Compose de produção separado,
  segredos por contrato e feature flag servida pela API (D8).

## 🏗️ Arquitetura

```text
                  ┌──────────────────────────────┐
navegador ──8080──▶ gateway (nginx + build React) │
                  └──┬────────────┬───────────┬──┘
           /api/produtos   /api/retiradas   /api/*
                     ▼            ▼           ▼
               ┌─────────┐  ┌─────────┐  ┌─────────┐
               │producao │  │entrega  │  │nucleo   │
               │  :8082  │  │  :8083  │  │  :8081  │
               └────┬────┘  └────┬────┘  └──┬───┬──┘
                    │            │  /interno│   │/interno
                    │            ◀──────────┘   │
                    │            │ outbox       │
                    │  ┌─────────▼─────────┐    │
             evento ◀──│     rabbitmq      │    │
                    │  └───────────────────┘    │
                    ◀───────────────────────────┘
               producao.db   entrega.db      nucleo.db
```

O núcleo reúne Pedido, Faturamento e Usuário, e chama Produção e
Entrega por REST síncrono, direto pelo nome do serviço na rede do
Compose. Os endpoints `/interno/**` não passam pelo gateway.

A confirmação da retirada grava o evento no outbox na mesma transação
da reserva e o RabbitMQ entrega a Produção, que baixa o estoque de
forma idempotente — o caminho `outbox → broker → consumidor` é o D4.

### Leitura separada da escrita (D6)

```text
ESCRITA (forte)                      LEITURA (eventual)
POST /api/pedidos                    GET /api/consultas/pedidos
      │                                        ▲
      │ pedido + item + fatura                 │ 1 consulta, 0 chamadas remotas
      │ + evento, no MESMO commit              │
      ▼                                        │
  outbox do nucleo ──┐              ┌── pedido_consulta (projecao)
                     │              │          ▲
  outbox da Entrega ─┼─▶ rabbitmq ──┤          │ aplica cada evento
  (atendimento,      │   5 chaves   └─▶ evento_recebido (a fita)
   retirada)         │                         │
                     └─── POST /interno/projecoes/pedidos/replay
                          apaga a projecao e reaplica a fita inteira
```

A tela "Meus pedidos" fazia **duas** requisições (núcleo + Entrega) e
juntava as duas por `pedidoId` no navegador, a cada três segundos.
Agora faz **uma**, na projeção. O preço é consistência eventual, e
está medido no [ADR-0011](docs/adr/0011-read-model-de-pedidos-alimentado-por-eventos.md).

Os cinco eventos: `PedidoCriado` e `PedidoStatusAlterado` (núcleo),
`AtendimentoReservado`, `AtendimentoLiberado` e `RetiradaConfirmada`
(Entrega). Todos passam pelo outbox do serviço que os publica.

### Resiliência e rastreio (D7)

Toda chamada do núcleo para Produção e Entrega tem **timeout** (2 s para
conectar, 3 s para responder) e passa por um **circuit breaker por
serviço** — Produção doente não derruba a Entrega.

O **retry é por operação, não por serviço**, e essa é a decisão que vale
olhar:

| Operação | Retry | Por quê |
| :--- | :---: | :--- |
| ler produto, verificar janela | ✅ | leitura; repetir é inofensivo |
| devolver estoque, liberar vaga | ✅ | compensações idempotentes (ADR-0010) |
| **reservar estoque** | ❌ | grava linha nova e baixa o lote a cada chamada |
| **reservar atendimento** | ❌ | índice único parcial recusa a segunda tentativa |

E o breaker **ignora 4xx**: "estoque insuficiente" é um serviço vivo
dizendo não. Se contasse como falha, uma feira cheia abriria o circuito
no dia de maior movimento.

```text
navegador ──X-Correlation-Id──▶ gateway ──▶ nucleo
                                              │  MDC: correlacao=abc
                          ┌───────────────────┤
            cabecalho HTTP│                   │campo no PAYLOAD do evento
                          ▼                   ▼
                   producao / entrega     outbox_evento
                   MDC: correlacao=abc         │
                                               ▼  (commit; a requisicao acabou)
                                     rele ──▶ rabbitmq ──▶ consumidor
                                                      MDC: correlacao=abc
```

O id de correlação viaja **dentro do payload do evento**, e não num
cabeçalho de mensagem: entre o POST e a projeção existem um commit, um
relê agendado e um broker, e ali não há thread nem requisição de onde
propagar contexto. Ver o
[ADR-0012](docs/adr/0012-resiliencia-por-operacao-e-rastreio-que-atravessa-o-outbox.md).

```bash
# o id volta na resposta e aparece em toda linha de log dos tres servicos
curl -s -i localhost:8080/api/produtos -H 'X-Correlation-Id: teste-manual' | head -20
docker compose logs nucleo | grep teste-manual

# estado dos circuitos
docker compose exec nucleo curl -s localhost:8081/actuator/circuitbreakers
```

📖 **Contratos dos serviços extraídos:**
[Produção](contracts/producao.yaml) · [Entrega](contracts/entrega.yaml)

📖 **ADRs desta extração:** [0003 — Extração de Produção e
Entrega](docs/adr/0003-extracao-de-producao-e-entrega.md) ·
[0004 — Banco por serviço com SQLite](docs/adr/0004-banco-por-servico-com-sqlite.md) ·
[0005 — Contratos OpenAPI contract-first](docs/adr/0005-contratos-openapi-contract-first.md) ·
[0006 — Compose e nginx como API Gateway](docs/adr/0006-compose-e-nginx-como-api-gateway.md) ·
[0007 — Testes depois da extração](docs/adr/0007-testes-depois-da-extracao.md) ·
[0008 — Mensageria com RabbitMQ e outbox](docs/adr/0008-mensageria-rabbitmq-e-outbox.md) ·
[0009 — Qualidade contínua com SonarCloud](docs/adr/0009-qualidade-continua-com-sonarcloud.md) ·
[0010 — SAGA orquestrada com compensação](docs/adr/0010-saga-orquestrada-com-compensacao.md) ·
[0011 — Read model de pedidos alimentado por eventos](docs/adr/0011-read-model-de-pedidos-alimentado-por-eventos.md) ·
[0012 — Resiliência por operação e rastreio que atravessa o outbox](docs/adr/0012-resiliencia-por-operacao-e-rastreio-que-atravessa-o-outbox.md) ·
[0013 — Entrega por imagem versionada e roteiro do caos](docs/adr/0013-entrega-por-imagem-versionada-e-roteiro-do-caos.md)

## ▶️ Como Utilizar

1. Clone o repositório:

```bash
git clone https://github.com/gilmar-filho/hortalicas-feiralivre.git
cd hortalicas-feiralivre
```

1. Suba tudo com Docker (constrói as quatro imagens e espera os
   serviços ficarem saudáveis antes de devolver o terminal):

```bash
docker compose up --build --wait
```

Depois disso, abra `http://localhost:8080`.

1. Para desenvolver o frontend separadamente, com o Compose no ar:

```bash
cd frontend && npm run dev
```

O Vite repassa `/api` para `http://localhost:8080` (o gateway).

1. Testes de cada serviço:

```bash
cd servicos/<servico> && mvn test   # nucleo, producao ou entrega
```

1. Teste ponta a ponta (sobe o Compose inteiro com Testcontainers):

```bash
cd e2e && mvn verify
```

1. Verifique os workflows de CI:

Qualquer Pull Request aberto passará automaticamente pelas verificações de `Build` (arquivos obrigatórios), `Testes` (matriz por serviço), `Ponta a ponta` e `Lint` (formatação markdown) configuradas no arquivo `.github/workflows/ci.yml`.

> No dia da apresentação, construa as imagens com antecedência: o
> primeiro `--build` de um clone limpo baixa as dependências de três
> projetos Maven mais o npm, e a rede da sala pode não ser confiável.

## 🚀 Entrega e operação (D8)

### Do zero, em três comandos

```bash
git clone https://github.com/gilmar-filho/hortalicas-feiralivre.git
cd hortalicas-feiralivre
docker compose up --build --wait
```

Abra `http://localhost:8080`. Requisitos: **Docker** com Compose e **8 GB de
RAM** (sobem cinco containers, três bancos e um broker). Nada mais precisa
estar instalado — Java, Maven e Node rodam dentro das imagens.

> No dia da apresentação, construa as imagens com antecedência: o primeiro
> `--build` de um clone limpo baixa as dependências de três projetos Maven mais
> o npm, e a rede da sala pode não ser confiável.

### Subir imagens publicadas, em vez de construir

O workflow **Release** publica as quatro imagens no
[GHCR](https://github.com/gilmar-filho/hortalicas-feiralivre/pkgs/container/hortalicas-feiralivre%2Fnucleo)
a cada entrada na `main`, com duas tags: a do **SHA do commit** (imutável) e
`latest`.

```bash
cp .env.example .env          # e preencha RABBITMQ_USUARIO e RABBITMQ_SENHA
docker compose -f compose.prod.yaml --env-file .env up -d --wait
```

`compose.prod.yaml` **baixa** as imagens em vez de construir, carrega só os
seeds obrigatórios (sem o usuário de demonstração), não publica a porta do
painel do RabbitMQ e exige credenciais de broker. Para um deploy reprodutível
de verdade, fixe `VERSAO=<sha>` no `.env` — `latest` não é imutável.

### Segredos

O `.env` está no `.gitignore` e **nunca** é versionado. O `.env.example` é o
**contrato**: lista as chaves sem nenhum valor.

As duas obrigatórias usam a forma `${VARIAVEL:?mensagem}` do Compose — subir
sem elas **falha na hora**, nomeando a variável que falta, em vez de subir com
`guest/guest` e ninguém perceber.

O job **Build** do CI tem um portão que falha se um `.env` for versionado, se o
`.env.example` tiver valor preenchido, se aparecer padrão de credencial em
arquivo versionado, ou se o `compose.prod.yaml` ganhar uma seção `build`.

### A chave de emergência

```bash
curl -s localhost:8080/api/configuracao
# {"leituraPelaProjecao":true}

FLAG_LEITURA_PELA_PROJECAO=false docker compose up -d --force-recreate nucleo
```

Com a flag em `false`, a tela de pedidos volta a compor no navegador — o
caminho de antes do D6, que não depende do broker nem da projeção. O valor vem
do **servidor**, não do build do frontend: uma flag compilada no JavaScript
exigiria rebuild e deploy novo para ser virada, que é o que não se tem no
momento em que ela é necessária.

### Roteiro do caos

Sete falhas injetadas, uma por vez, cada uma imprimindo **o que esperar antes
de agir**:

```bash
docker compose up -d --wait
./scripts/caos.sh            # lista os cenários
./scripts/caos.sh c2         # a Produção cai: o circuito abre
./scripts/caos.sh todos
```

| # | Falha | Padrão que responde |
| :-- | :--- | :--- |
| C1 | o broker cai | outbox transacional (D4/D6) |
| C2 | a Produção cai | circuit breaker (D7) |
| C3 | a Produção congela | timeout (D7) |
| C4 | a projeção corrompe | replay da fita (D6) |
| C5 | investigar um pedido | id de correlação (D7) |
| C6 | projeção atrasada, sem tempo de investigar | feature flag (D8) |
| C7 | um passo da transação falha | compensação da SAGA (D5) |

👉 [Roteiro do caos, cenário por cenário](docs/roteiro-do-caos.md) ·
[ADR-0013](docs/adr/0013-entrega-por-imagem-versionada-e-roteiro-do-caos.md)

> ⚠️ **A autenticação não está em ordem.** A senha é guardada e comparada em
> texto puro (`WHERE email=? AND senha=?`). O D8 consertou dois vazamentos
> (o usuário semeado com senha padrão e a API que devolvia a senha num
> `SELECT *`), e isso **não** conserta o armazenamento. Está declarado no
> ADR-0013 para que ninguém conclua o contrário.

## 🗄️ Banco de dados local

Cada serviço guarda o próprio banco SQLite em um volume do Compose
(`nucleo-dados`, `producao-dados`, `entrega-dados`), ou em
`servicos/<servico>/data/<servico>.db` quando roda fora do Docker. Os
arquivos antigos `servicos/nucleo/data/feira-livre.db` e
`servicos/nucleo/data/feira-livre-v2.db` não são mais lidos por nenhum
serviço e podem ser apagados. Para zerar os dados do Compose:
`docker compose down -v`.

## 👥 Equipe e Organização

| Membro | GitHub |
| :---: | :---: |
| gilmar-filho | [@gilmar-filho](https://github.com/gilmar-filho) |
| juliaaribeiro | [@juliaaribeiro](https://github.com/juliaaribeiro) |
| FixRuan | [@FixRuan](https://github.com/FixRuan) |
| SamuVanoni | [@SamuVanoni](https://github.com/SamuVanoni) |

📖 **Para saber mais sobre os papéis de cada membro e como a equipe rotaciona responsabilidades ao longo do semestre, acesse:**

👉 [Organização da Equipe](docs/equipe.md)

## 📄 Licença

Este projeto está licenciado sob a licença **MIT**.
