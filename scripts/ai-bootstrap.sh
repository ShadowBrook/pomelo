#!/usr/bin/env bash
# ================================================================
# AI bot 账号初始化（幂等）：注册/登录 bot 账号 → 写 conf/ai.env
# → 把 bot userId 写入 .env 的 POMELO_AI_BOT_USER_ID（compose 传给 pomelo 做
# stream.botUserIds 白名单）→ 重建 pomelo 与 ai。
#
# 用法：
#   scripts/ai-bootstrap.sh                       # 默认 ai_assistant
#   BOT_USER=my_bot BOT_PASSWORD=... scripts/ai-bootstrap.sh
#   SKIP_RECREATE=1 scripts/ai-bootstrap.sh       # 只注册/写 env，不动容器
#
# 前置：本地栈已启动（pomelo API 可达）。
# ================================================================
set -euo pipefail

cd "$(dirname "$0")/.."

API="${POMELO_AI_API_BASE:-https://127.0.0.1:8888}"
BOT_USER="${BOT_USER:-ai_assistant}"
BOT_PASSWORD="${BOT_PASSWORD:-ai_assistant_dev}"
AI_ENV="conf/ai.env"
COMPOSE_ENV=".env"

say() { printf '%s\n' "$*"; }

# 服务端自签证书：本机初始化用 -k（与浏览器/客户端的信任方式不同，仅本地脚本）
register_or_login() {
  local body status
  body=$(curl -sk -X POST "$API/api/user/register" \
    -H 'Content-Type: application/json' \
    -d "{\"userName\":\"$BOT_USER\",\"password\":\"$BOT_PASSWORD\",\"nickname\":\"AI 助手\"}" \
    -w '\n%{http_code}')
  status=$(printf '%s' "$body" | tail -n1)
  if [ "$status" = "201" ] || [ "$status" = "200" ]; then
    printf '%s' "$body" | sed '$d'
    return 0
  fi
  # 409 用户名已存在：直接登录
  curl -sk -X POST "$API/api/user/login" \
    -H 'Content-Type: application/json' \
    -d "{\"userName\":\"$BOT_USER\",\"password\":\"$BOT_PASSWORD\"}"
}

say "==> 注册/登录 bot 账号 $BOT_USER（$API）"
resp=$(register_or_login)
userId=$(printf '%s' "$resp" | grep -o '"userId":"[0-9]*"' | head -1 | cut -d'"' -f4)
if [ -z "$userId" ]; then
  say "!! 注册/登录失败，响应：$resp" >&2
  exit 1
fi
say "    bot userId=$userId"

# conf/ai.env：bot 账号与模型凭据（git 已忽略，不入库）
if [ -f "$AI_ENV" ]; then
  say "==> 保留已有 $AI_ENV（仅确保账号两项正确）"
  grep -q '^POMELO_AI_BOT_USER_NAME=' "$AI_ENV" 2>/dev/null \
    && sed -i.bak "s|^POMELO_AI_BOT_USER_NAME=.*|POMELO_AI_BOT_USER_NAME=$BOT_USER|" "$AI_ENV" \
    || echo "POMELO_AI_BOT_USER_NAME=$BOT_USER" >> "$AI_ENV"
  grep -q '^POMELO_AI_BOT_PASSWORD=' "$AI_ENV" 2>/dev/null \
    && sed -i.bak "s|^POMELO_AI_BOT_PASSWORD=.*|POMELO_AI_BOT_PASSWORD=$BOT_PASSWORD|" "$AI_ENV" \
    || echo "POMELO_AI_BOT_PASSWORD=$BOT_PASSWORD" >> "$AI_ENV"
  rm -f "$AI_ENV.bak"
else
  say "==> 生成 $AI_ENV（format=echo，接真实模型时改成 openai/anthropic 并填 baseUrl/apiKey/model）"
  cat > "$AI_ENV" <<EOF
# pomelo-ai 运行时配置（不入库）。改完 docker compose up -d ai 生效。
POMELO_AI_BOT_USER_NAME=$BOT_USER
POMELO_AI_BOT_PASSWORD=$BOT_PASSWORD
POMELO_AI_FORMAT=echo
POMELO_AI_BASE_URL=https://api.deepseek.com
POMELO_AI_MODEL=deepseek-chat
POMELO_AI_API_KEY=
EOF
fi

# .env：compose 变量替换把 bot id 传给 pomelo 的 POMELO_STREAM_BOTUSERIDS
say "==> 写入 $COMPOSE_ENV 的 POMELO_AI_BOT_USER_ID"
if [ -f "$COMPOSE_ENV" ] && grep -q '^POMELO_AI_BOT_USER_ID=' "$COMPOSE_ENV"; then
  sed -i.bak "s|^POMELO_AI_BOT_USER_ID=.*|POMELO_AI_BOT_USER_ID=$userId|" "$COMPOSE_ENV"
else
  printf 'POMELO_AI_BOT_USER_ID=%s\n' "$userId" >> "$COMPOSE_ENV"
fi
rm -f "$COMPOSE_ENV.bak"

if [ "${SKIP_RECREATE:-0}" = "1" ]; then
  say "==> 跳过容器重建（SKIP_RECREATE=1）；生效需：docker compose up -d --force-recreate pomelo ai"
  exit 0
fi

say "==> 重建 pomelo（加载流式白名单）与 ai"
docker compose up -d --force-recreate pomelo ai
say "==> 完成。查看日志：docker logs -f pomelo-ai"
