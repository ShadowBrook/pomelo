#!/usr/bin/env bash
# 定时维护 im_message_c2c 按月分区与去重表清理（建议每月/每周 cron 执行）。
# 环境变量：
#   DATABASE_URL      PostgreSQL 连接串（必填，如 postgres://pomelo:xxx@127.0.0.1:5432/pomelo_db）
#   MONTHS_AHEAD      预建未来月数（默认 6）
#   RETENTION_MONTHS  在线保留月数（默认 0=不自动卸载旧分区；设 >0 时自动 DETACH CONCURRENTLY）
#   DEDUP_RETENTION_DAYS 幂等去重表保留天数（默认 30）
set -euo pipefail

: "${DATABASE_URL:?请设置 DATABASE_URL}"
MONTHS_AHEAD="${MONTHS_AHEAD:-6}"
RETENTION_MONTHS="${RETENTION_MONTHS:-0}"
DEDUP_RETENTION_DAYS="${DEDUP_RETENTION_DAYS:-30}"

psql "${DATABASE_URL}" -v ON_ERROR_STOP=1 -c "SELECT pomelo_ensure_c2c_partitions(${MONTHS_AHEAD});"

psql "${DATABASE_URL}" -v ON_ERROR_STOP=1 -c \
  "DELETE FROM im_message_c2c_dedup WHERE created_at < (EXTRACT(EPOCH FROM (now() - interval '${DEDUP_RETENTION_DAYS} days')) * 1000)::BIGINT;"

if [ "${RETENTION_MONTHS}" -gt 0 ]; then
  cutoff_ym=$(date -u -v-"${RETENTION_MONTHS}"m +%Y%m 2>/dev/null || date -u -d "${RETENTION_MONTHS} months ago" +%Y%m)
  echo "卸载早于 ${cutoff_ym} 的 im_message_c2c 分区（保留为独立表供 pg_dump 归档后手动 DROP）"
  parts=$(psql "${DATABASE_URL}" -tAc "
    SELECT c.relname FROM pg_inherits i
    JOIN pg_class p ON p.oid = i.inhparent
    JOIN pg_class c ON c.oid = i.inhrelid
    WHERE p.relname = 'im_message_c2c'
      AND c.relname ~ '^im_message_c2c_[0-9]{6}\$'
      AND substring(c.relname from 16 for 6) < '${cutoff_ym}';
  ")
  for part in ${parts}; do
    echo "Detaching ${part}..."
    psql "${DATABASE_URL}" -v ON_ERROR_STOP=1 -c "ALTER TABLE im_message_c2c DETACH PARTITION ${part} CONCURRENTLY;"
  done
fi
