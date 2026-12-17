#!/usr/bin/env bash
# Sobe o ledger-api localmente (Linux/WSL). Uso: ./dev.sh [up|down|reset|logs|status|validate]
set -euo pipefail
cd "$(dirname "$0")"

acao="${1:-up}"

falha() { echo "ERRO: $*" >&2; exit 1; }

checar_docker() {
  command -v docker >/dev/null 2>&1 || falha "Docker não encontrado. Instale o Docker Desktop (WSL2) ou o Docker Engine."
  docker info >/dev/null 2>&1 || falha "O Docker não está rodando. Abra o Docker Desktop e tente de novo."
  docker compose version >/dev/null 2>&1 || falha "Docker Compose v2 não encontrado (comando 'docker compose')."
}

ler_env() {
  if [[ ! -f .env ]]; then
    cp .env.example .env
    echo "Criado .env a partir do .env.example"
  fi
  APP_PORT="$(grep -E '^APP_PORT=' .env | cut -d= -f2 | tr -d '\r' || true)"
  DB_PORT="$(grep -E '^DB_PORT=' .env | cut -d= -f2 | tr -d '\r' || true)"
  APP_PORT="${APP_PORT:-8060}"
  DB_PORT="${DB_PORT:-5460}"
  DEV_API_KEY="$(grep -E '^DEV_API_KEY=' .env | cut -d= -f2 | tr -d '\r' || true)"
  DEV_API_KEY="${DEV_API_KEY:-lg_dev_matheus_123}"
}

porta_ocupada() {
  (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null
}

checar_portas() {
  if [[ -n "$(docker compose ps -q --status running app 2>/dev/null)" ]]; then
    return
  fi
  for porta in "$APP_PORT" "$DB_PORT"; do
    if porta_ocupada "$porta"; then
      dono="$(docker ps --filter "publish=$porta" --format '{{.Names}}' | head -n1)"
      falha "porta $porta em uso${dono:+ pelo container $dono}. Pare o outro processo ou mude a porta no .env."
    fi
  done
}

avisar_mnt_c() {
  if grep -qi microsoft /proc/version 2>/dev/null && [[ "$PWD" == /mnt/* ]]; then
    echo "AVISO: o projeto está em $PWD (disco do Windows); no WSL o build fica lento. Prefira clonar em ~/."
  fi
}

subir() {
  checar_docker
  ler_env
  avisar_mnt_c
  checar_portas
  echo "Subindo a stack (o primeiro build baixa o Gradle e as dependências; pode levar alguns minutos)..."
  docker compose up -d --build --wait
  echo
  echo "ledger-api no ar:"
  echo "  Saúde:  http://localhost:${APP_PORT}/actuator/health"
  echo "  Swagger UI: http://localhost:${APP_PORT}/swagger-ui.html"
  echo "  Banco:  postgresql://ledger@localhost:${DB_PORT}/ledger"
  echo "  Chave de API (usuário Matheus, admin): ${DEV_API_KEY}"
  echo "  Exemplo: curl -H 'Authorization: Bearer ${DEV_API_KEY}' http://localhost:${APP_PORT}/v1/reconciliation"
}

# Confere a API de ponta a ponta (validate/validate.mjs); sobe a stack antes, se preciso.
validar() {
  command -v node >/dev/null 2>&1 || falha "Node.js não encontrado (a validação usa Node 20+). Instale com 'nvm install --lts'."
  ler_env
  curl -fsS "http://localhost:${APP_PORT}/actuator/health/readiness" >/dev/null 2>&1 || subir
  node validate/validate.mjs --base-url "http://localhost:${APP_PORT}" --key "$DEV_API_KEY"
}

case "$acao" in
  up)
    subir
    ;;
  validate)
    validar
    ;;
  down)
    checar_docker
    docker compose down
    ;;
  reset)
    checar_docker
    if [[ "${2:-}" != "-y" ]]; then
      read -r -p "Isto apaga o banco local (volume). Continuar? [s/N] " resposta
      [[ "$resposta" =~ ^[sS]$ ]] || { echo "Cancelado."; exit 0; }
    fi
    docker compose down -v
    exec "$0" up
    ;;
  logs)
    checar_docker
    docker compose logs -f --tail=200
    ;;
  status)
    checar_docker
    ler_env
    docker compose ps
    if curl -fsS "http://localhost:${APP_PORT}/actuator/health/readiness" >/dev/null 2>&1; then
      echo "Saúde: OK (http://localhost:${APP_PORT}/actuator/health)"
    else
      echo "Saúde: fora do ar"
    fi
    ;;
  *)
    falha "ação desconhecida: $acao (use up, down, reset, logs, status ou validate)"
    ;;
esac
