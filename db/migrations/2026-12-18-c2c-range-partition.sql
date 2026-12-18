-- ============================================================================
-- 既有库迁移：将 im_message_c2c 从 HASH(sender_id) 切换为按月 RANGE(created_at)
-- 适用场景：已存在旧数据卷的 PostgreSQL 实例（全新库执行 db/schema.sql 即可）。
-- 建议在维护窗口暂停 logic-server 写入后执行；确认无误后再手动 DROP im_message_c2c_legacy。
-- ============================================================================

BEGIN;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_class c
        JOIN pg_partitioned_table pt ON pt.partrelid = c.oid
        WHERE c.relname = 'im_message_c2c' AND pt.partstrat = 'r'
    ) THEN
        RAISE NOTICE 'im_message_c2c 已是 RANGE 分区，跳过迁移';
        RETURN;
    END IF;

    ALTER TABLE im_message_c2c RENAME TO im_message_c2c_legacy;
    ALTER INDEX IF EXISTS idx_c2c_conversation RENAME TO idx_c2c_conversation_legacy;
    ALTER INDEX IF EXISTS idx_c2c_recipient_seq RENAME TO idx_c2c_recipient_seq_legacy;
    ALTER INDEX IF EXISTS idx_c2c_recipient_pending RENAME TO idx_c2c_recipient_pending_legacy;
    ALTER INDEX IF EXISTS idx_c2c_created_at_brin RENAME TO idx_c2c_created_at_brin_legacy;

    CREATE TABLE im_message_c2c (
        id              BIGINT       NOT NULL,
        sender_id       BIGINT       NOT NULL,
        recipient_id    BIGINT       NOT NULL,
        conversation_id VARCHAR(48)  NOT NULL,
        msg_type        SMALLINT     NOT NULL,
        content         TEXT,
        seq             BIGINT       NOT NULL,
        status          SMALLINT     NOT NULL DEFAULT 0,
        created_at      BIGINT       NOT NULL,
        client_msg_id   BIGINT       NOT NULL,
        PRIMARY KEY (id, created_at)
    ) PARTITION BY RANGE (created_at);

    CREATE TABLE im_message_c2c_default PARTITION OF im_message_c2c DEFAULT;
END $$;

-- 预建历史跨度与未来 6 个月的月分区
DO $$
DECLARE
    min_ms BIGINT;
    max_ms BIGINT;
    cur_ts TIMESTAMPTZ;
    end_ts TIMESTAMPTZ;
    next_ts TIMESTAMPTZ;
    part_name TEXT;
BEGIN
    IF to_regclass('im_message_c2c_legacy') IS NULL THEN
        RETURN;
    END IF;

    SELECT min(created_at), max(created_at) INTO min_ms, max_ms FROM im_message_c2c_legacy;
    IF min_ms IS NOT NULL THEN
        cur_ts := date_trunc('month', to_timestamp(min_ms / 1000.0) AT TIME ZONE 'UTC');
        end_ts := date_trunc('month', GREATEST(to_timestamp(max_ms / 1000.0), now()) AT TIME ZONE 'UTC') + interval '6 months';
        WHILE cur_ts <= end_ts LOOP
            next_ts := cur_ts + interval '1 month';
            part_name := 'im_message_c2c_' || to_char(cur_ts, 'YYYYMM');
            IF to_regclass(part_name) IS NULL THEN
                EXECUTE format(
                    'CREATE TABLE %I PARTITION OF im_message_c2c FOR VALUES FROM (%s) TO (%s)',
                    part_name,
                    (EXTRACT(EPOCH FROM cur_ts) * 1000)::BIGINT,
                    (EXTRACT(EPOCH FROM next_ts) * 1000)::BIGINT
                );
            END IF;
            cur_ts := next_ts;
        END LOOP;
    END IF;

    INSERT INTO im_message_c2c (id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at, client_msg_id)
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at, client_msg_id
    FROM im_message_c2c_legacy
    ON CONFLICT DO NOTHING;

    -- 回填最近 30 天的幂等去重表
    CREATE TABLE IF NOT EXISTS im_message_c2c_dedup (
        sender_id     BIGINT NOT NULL,
        client_msg_id BIGINT NOT NULL,
        message_id    BIGINT NOT NULL,
        created_at    BIGINT NOT NULL,
        PRIMARY KEY (sender_id, client_msg_id)
    );
    INSERT INTO im_message_c2c_dedup (sender_id, client_msg_id, message_id, created_at)
    SELECT sender_id, client_msg_id, id, created_at
    FROM im_message_c2c_legacy
    WHERE created_at >= (EXTRACT(EPOCH FROM (now() - interval '30 days')) * 1000)::BIGINT
    ON CONFLICT DO NOTHING;
END $$;

CREATE INDEX IF NOT EXISTS idx_c2c_conversation ON im_message_c2c (conversation_id, created_at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_c2c_recipient_seq ON im_message_c2c (recipient_id, seq);
CREATE INDEX IF NOT EXISTS idx_c2c_recipient_pending ON im_message_c2c (recipient_id, seq) WHERE status < 2;
CREATE INDEX IF NOT EXISTS idx_c2c_created_at_brin ON im_message_c2c USING BRIN (created_at);
CREATE INDEX IF NOT EXISTS idx_c2c_dedup_created_at ON im_message_c2c_dedup (created_at);

COMMIT;

-- 迁移校验通过后（例如 SELECT count(*) FROM im_message_c2c;），手动清理旧表：
-- DROP TABLE im_message_c2c_legacy;
