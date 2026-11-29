#!/usr/bin/env bash
# Roteiro do caos (D8): injeta uma falha de cada vez e mostra o que o sistema
# faz. Cada cenario imprime O QUE ESPERAR antes de agir, para que a diferenca
# entre o esperado e o observado fique visivel na tela.
#
#   ./scripts/caos.sh            lista os cenarios
#   ./scripts/caos.sh c1         roda um
#   ./scripts/caos.sh todos      roda todos, em ordem
#
# Alvo: Windows + Git Bash, Linux e macOS. Sem jq e sem nenhuma ferramenta
# fora do que o projeto ja exige (docker, curl) -- o ambiente da sala de aula
# nao tem o que a sua maquina tem.

set -uo pipefail

BASE="${BASE:-http://localhost:8080}"
COMPOSE="${COMPOSE:-docker compose}"

azul()  { printf '\033[1;34m%s\033[0m\n' "$*"; }
verde() { printf '\033[0;32m%s\033[0m\n' "$*"; }
ocre()  { printf '\033[0;33m%s\033[0m\n' "$*"; }
cinza() { printf '\033[0;90m%s\033[0m\n' "$*"; }

titulo() { echo; azul "=============================================================="; azul "$*"; azul "=============================================================="; }
esperar() { ocre "O QUE ESPERAR: $*"; }
passo()   { cinza "  \$ $*"; }

exigir() {
  command -v "$1" >/dev/null 2>&1 && return 0
  echo "ERRO: '$1' nao esta no PATH. O roteiro do caos precisa de docker e curl." >&2
  exit 1
}

# Le o estado de um circuito sem jq. Se o formato da resposta mudar, imprime o
# JSON cru em vez de devolver vazio em silencio -- um roteiro que mente e pior
# que um roteiro que nao roda.
estado_do_circuito() {
  local servico="$1" json estado
  json=$(nucleo_curl "/actuator/circuitbreakers")
  estado=$(printf '%s' "$json" \
    | tr '{' '\n' \
    | grep -A2 "\"$servico\"" \
    | grep -oE '"state":"[A-Z_]+"' \
    | head -1 \
    | grep -oE '[A-Z_]+"$' \
    | tr -d '"')
  if [ -z "$estado" ]; then
    estado=$(printf '%s' "$json" | grep -oE '"state":"[A-Z_]+"' | head -1 | grep -oE '[A-Z_]+"$' | tr -d '"')
  fi
  if [ -z "$estado" ]; then
    echo "DESCONHECIDO (resposta inesperada do actuator, veja abaixo)" >&2
    printf '%s\n' "$json" >&2
    return 1
  fi
  printf '%s\n' "$estado"
}

nucleo_curl() { $COMPOSE exec -T nucleo curl -fsS "http://localhost:8081$1" 2>/dev/null; }

pedir() {
  curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/api/pedidos" \
    -H 'Content-Type: application/json' \
    -H "X-Correlation-Id: caos-$(date +%s)" \
    -d '{"produtoId":1,"quantidade":1,"horarioRetiradaId":1,"dataRetirada":"'"$(data_da_janela)"'","compradorId":1}'
}

# A janela semeada e no sabado (dia_semana 6). O pedido precisa cair num sabado
# futuro, senao a resposta e 400 por data fora da janela -- e o cenario falharia
# por motivo errado.
data_da_janela() {
  local dias=1
  while [ "$dias" -le 14 ]; do
    if [ "$(date -d "+$dias day" +%u 2>/dev/null || true)" = "6" ]; then
      date -d "+$dias day" +%F
      return 0
    fi
    dias=$((dias + 1))
  done
  date -d "+7 day" +%F 2>/dev/null || echo "2030-01-05"
}

aguardar_compose() {
  titulo "Preparando: o Compose precisa estar no ar e saudavel"
  passo "$COMPOSE up -d --wait"
  $COMPOSE up -d --wait || { echo "ERRO: o Compose nao subiu. Rode '$COMPOSE logs' e volte." >&2; exit 1; }
  verde "Compose no ar. Gateway em $BASE"
}

# ---------------------------------------------------------------------------

c1() {
  titulo "C1 - O broker cai: o pedido continua, a LEITURA atrasa"
  esperar "o POST /api/pedidos responde 200 (o outbox nao depende do broker),"
  esperar "e o pedido NAO aparece em /api/consultas/pedidos enquanto o broker"
  esperar "estiver fora. Nada de erro em tela: a leitura fica velha, nao vazia."

  passo "$COMPOSE stop rabbitmq"
  $COMPOSE stop rabbitmq >/dev/null

  echo "  -> criando um pedido com o broker fora..."
  local status; status=$(pedir)
  echo "     POST /api/pedidos -> HTTP $status"
  [ "$status" = "200" ] && verde "     OK: a escrita nao depende do broker." \
                        || ocre "     Atencao: esperava 200. Veja '$COMPOSE logs nucleo'."

  echo "  -> a projecao parou de receber eventos; o outbox acumula PENDENTE."
  passo "$COMPOSE logs --tail 5 nucleo | grep Outbox"
  $COMPOSE logs --tail 40 nucleo 2>/dev/null | grep -i "outbox" | tail -3 || cinza "     (sem linha de outbox ainda; o rele roda a cada 1s)"

  echo "  -> religando o broker..."
  passo "$COMPOSE start rabbitmq"
  $COMPOSE start rabbitmq >/dev/null
  sleep 15
  verde "     O rele publica o acumulado e a projecao se atualiza sozinha."
  echo "  -> pedidos na projecao agora:"
  curl -s "$BASE/api/consultas/pedidos?compradorId=1" | head -c 400; echo
}

c2() {
  titulo "C2 - A Producao cai: o CIRCUITO abre e o nucleo nao morre"
  esperar "depois de algumas falhas o circuito 'producao' vai para OPEN,"
  esperar "as chamadas passam a falhar RAPIDO (sem esperar o timeout),"
  esperar "o /actuator/health do nucleo continua UP -- e por isso o Docker nao"
  esperar "reinicia justamente o container que esta se protegendo."

  echo "  -> estado inicial do circuito: $(estado_do_circuito producao || true)"
  passo "$COMPOSE stop producao"
  $COMPOSE stop producao >/dev/null

  echo "  -> seis pedidos contra a Producao fora do ar:"
  local i; for i in 1 2 3 4 5 6; do printf '     tentativa %s -> HTTP %s\n' "$i" "$(pedir)"; done

  echo "  -> estado do circuito agora: $(estado_do_circuito producao || true)"
  echo "  -> saude do nucleo:"
  nucleo_curl "/actuator/health" | head -c 200; echo
  verde "     Se o status acima e UP com o circuito OPEN, o C2 passou."

  echo "  -> as rotas que NAO dependem da Producao seguem no ar:"
  printf '     GET /api/usuario/atual -> HTTP %s\n' "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/api/usuario/atual?usuarioId=1")"

  passo "$COMPOSE start producao"
  $COMPOSE start producao >/dev/null
  sleep 20
  echo "  -> depois da espera o circuito volta: $(estado_do_circuito producao || true)"
}

c3() {
  titulo "C3 - A Producao congela: o TIMEOUT desiste em 3s"
  esperar "com o container PAUSADO a conexao e aceita e ninguem responde."
  esperar "Sem timeout a thread ficaria presa para sempre; com timeout o pedido"
  esperar "falha em cerca de 3 segundos por tentativa."

  passo "$COMPOSE pause producao"
  $COMPOSE pause producao >/dev/null

  local inicio fim
  inicio=$(date +%s)
  echo "     POST /api/pedidos -> HTTP $(pedir)"
  fim=$(date +%s)
  echo "  -> demorou $((fim - inicio))s e desistiu."
  verde "     Sem timeout, isso nao teria terminado."

  passo "$COMPOSE unpause producao"
  $COMPOSE unpause producao >/dev/null
}

c4() {
  titulo "C4 - A projecao corrompe: o REPLAY reconstroi da fita"
  esperar "a projecao e apagada e reconstruida a partir de evento_recebido."
  esperar "O replay responde quantos eventos aplicou e quantos pedidos ficaram"
  esperar "visiveis -- e esses numeros tem de bater com o que havia antes."

  echo "  -> pedidos visiveis antes:"
  curl -s "$BASE/api/consultas/pedidos?compradorId=1" | grep -o '"id"' | wc -l

  passo "POST /interno/projecoes/pedidos/replay (so de dentro da rede do Compose)"
  $COMPOSE exec -T nucleo curl -fsS -X POST "http://localhost:8081/interno/projecoes/pedidos/replay"; echo

  echo "  -> pedidos visiveis depois:"
  curl -s "$BASE/api/consultas/pedidos?compradorId=1" | grep -o '"id"' | wc -l
  verde "     Os dois numeros iguais = a projecao e descartavel, a fita e a verdade."

  echo "  -> e o replay NAO e alcancavel de fora (o gateway responde 404):"
  printf '     POST %s/interno/projecoes/pedidos/replay -> HTTP %s\n' "$BASE" \
    "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/interno/projecoes/pedidos/replay")"
}

c5() {
  titulo "C5 - O rastro: um id de correlacao nos TRES servicos"
  esperar "o mesmo id aparece no log do nucleo, no da Producao/Entrega (veio"
  esperar "por cabecalho HTTP) e na linha da projecao (veio DENTRO do evento,"
  esperar "atravessando o outbox e o broker)."

  local id="caos-rastro-$(date +%s)"
  echo "  -> criando um pedido com X-Correlation-Id: $id"
  curl -s -o /dev/null -X POST "$BASE/api/pedidos" \
    -H 'Content-Type: application/json' -H "X-Correlation-Id: $id" \
    -d '{"produtoId":1,"quantidade":1,"horarioRetiradaId":1,"dataRetirada":"'"$(data_da_janela)"'","compradorId":1}'
  sleep 5

  local servico
  for servico in nucleo producao entrega; do
    echo "  --- $servico ---"
    $COMPOSE logs --tail 400 "$servico" 2>/dev/null | grep "$id" | tail -3 || cinza "     (nenhuma linha com o id)"
  done
  verde "     O id na linha da projecao e a prova de que o rastro atravessou o broker."
}

c6() {
  titulo "C6 - A flag de emergencia: a tela volta a nao depender do broker"
  esperar "com FLAG_LEITURA_PELA_PROJECAO=false o /api/configuracao muda, e a"
  esperar "tela passa a compor no navegador -- o caminho de antes do D6. E a"
  esperar "saida para o dia em que a projecao estiver atrasada e ninguem tiver"
  esperar "tempo de investigar."

  echo "  -> flags agora:"
  curl -s "$BASE/api/configuracao"; echo
  cinza "  Para virar a chave:"
  passo "FLAG_LEITURA_PELA_PROJECAO=false $COMPOSE up -d --force-recreate nucleo"
  cinza "  E para voltar, suba sem a variavel. Nao e automatizado aqui de"
  cinza "  proposito: virar flag em producao e decisao de gente, nao de script."
}

c7() {
  titulo "C7 - A SAGA compensa: estoque volta quando um passo falha"
  esperar "a janela de retirada tem capacidade 3. Ao estourar, o pedido e"
  esperar "recusado com 409 -- e o estoque que ja havia sido reservado VOLTA,"
  esperar "pela compensacao do D5. Nenhum lote fica preso a um pedido que nao"
  esperar "existe."

  echo "  -> estoque do produto 1 antes:"
  curl -s "$BASE/api/produtos?usuarioId=1" | grep -oE '"estoque":[0-9]+' | head -1

  echo "  -> enchendo a janela (cada comprador novo ocupa uma vaga):"
  local i comprador
  for i in 1 2 3 4 5; do
    comprador=$(curl -s -X POST "$BASE/api/usuario" -H 'Content-Type: application/json' \
      -d '{"nome":"caos","email":"caos-'"$(date +%s)-$i"'@local","senha":"123456"}' \
      | grep -oE '"id":[0-9]+' | head -1 | grep -oE '[0-9]+')
    printf '     comprador %s -> HTTP %s\n' "$comprador" \
      "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/api/pedidos" \
        -H 'Content-Type: application/json' \
        -d '{"produtoId":1,"quantidade":1,"horarioRetiradaId":1,"dataRetirada":"'"$(data_da_janela)"'","compradorId":'"$comprador"'}')"
  done
  verde "     O primeiro 409 acima e a SAGA recusando E compensando."
  echo "  -> estoque do produto 1 depois (o do pedido recusado voltou):"
  curl -s "$BASE/api/produtos?usuarioId=1" | grep -oE '"estoque":[0-9]+' | head -1
}

# ---------------------------------------------------------------------------

lista() {
  cat <<'FIM'
Roteiro do caos - hortalicas-feiralivre

  c1    O broker cai: o pedido continua, a leitura atrasa        (D4, D6)
  c2    A Producao cai: o circuito abre e o nucleo nao morre     (D7)
  c3    A Producao congela: o timeout desiste em 3s              (D7)
  c4    A projecao corrompe: o replay reconstroi da fita         (D6)
  c5    O rastro: um id de correlacao nos tres servicos          (D7)
  c6    A flag de emergencia: a tela deixa de depender do broker (D8)
  c7    A SAGA compensa: estoque volta quando um passo falha     (D5)

  todos Roda c1 a c7 em ordem.

Antes de rodar:  docker compose up -d --wait
Documentacao:    docs/roteiro-do-caos.md
FIM
}

case "${1:-}" in
  c1|c2|c3|c4|c5|c6|c7)
    exigir docker; exigir curl
    aguardar_compose
    "$1"
    ;;
  todos)
    exigir docker; exigir curl
    aguardar_compose
    c1; c2; c3; c4; c5; c6; c7
    titulo "Fim do roteiro"
    ;;
  *)
    lista
    ;;
esac
