-- ============================================================================
-- Pomelo IM 数据库初始化 + 迁移脚本（幂等：新库建表、旧库补列，可反复执行）
-- PostgreSQL 17+
--
-- 全新数据卷：由 docker-entrypoint-initdb.d 自动执行；
-- 既有数据卷：由 compose 的一次性服务 db-migrate 在每次 up -d 时执行（见 docker-compose.yml）。
-- 因此这里的每条语句都必须可重复执行——新增 DDL 一律用 IF NOT EXISTS 形态。
-- ============================================================================

-- 1. 用户表
--    id: Snowflake 全局唯一 ID（同时也是对外标识，替代原 NanoID user_id）
CREATE TABLE IF NOT EXISTS im_user (
    id         BIGINT       PRIMARY KEY,           -- Snowflake 全局唯一 ID（对外标识）
    user_name  VARCHAR(64)  UNIQUE NOT NULL,       -- 用户名（登录凭证）
    nickname   VARCHAR(128) NOT NULL,
    avatar     VARCHAR(512),                      -- 头像URL（对象 key）
    signature  VARCHAR(128) NOT NULL DEFAULT '',  -- 个性签名
    password   VARCHAR(256) NOT NULL,             -- PBKDF2 hash
    status     SMALLINT     NOT NULL DEFAULT 0,   -- 0=离线, 1=在线
    created_at BIGINT       NOT NULL,             -- Unix毫秒
    updated_at BIGINT       NOT NULL
);

COMMENT ON TABLE  im_user              IS '用户表';
COMMENT ON COLUMN im_user.id           IS 'Snowflake 全局唯一 ID（对外标识）';
COMMENT ON COLUMN im_user.user_name    IS '用户名（登录凭证）';
COMMENT ON COLUMN im_user.nickname     IS '昵称';
COMMENT ON COLUMN im_user.avatar       IS '头像URL';
COMMENT ON COLUMN im_user.password     IS '密码hash (PBKDF2)';
COMMENT ON COLUMN im_user.status       IS '0=离线, 1=在线';
COMMENT ON COLUMN im_user.created_at   IS '创建时间 (Unix毫秒)';
COMMENT ON COLUMN im_user.updated_at   IS '更新时间 (Unix毫秒)';

CREATE INDEX IF NOT EXISTS idx_user_status ON im_user(status);


-- 2. 群组元数据表
--    id: Snowflake 全局唯一 ID（同时也是对外标识，替代原 NanoID group_id）
CREATE TABLE IF NOT EXISTS im_group (
    id           BIGINT       PRIMARY KEY,              -- Snowflake 全局唯一 ID（对外标识）
    name         VARCHAR(128) NOT NULL,                 -- 群名
    avatar       VARCHAR(512),                         -- 群头像 URL
    description  TEXT,                                  -- 群公告/简介
    owner_id     BIGINT       NOT NULL,                  -- 群主 im_user.id (Snowflake)
    max_members  INT         NOT NULL DEFAULT 200,      -- 群成员上限
    created_at   BIGINT      NOT NULL,                  -- 创建时间 (Unix毫秒)
    updated_at   BIGINT      NOT NULL                   -- 更新时间 (Unix毫秒)
);

COMMENT ON TABLE  im_group                IS '群组元数据表';
COMMENT ON COLUMN im_group.id             IS 'Snowflake 全局唯一 ID（对外标识）';
COMMENT ON COLUMN im_group.name         IS '群名';
COMMENT ON COLUMN im_group.avatar       IS '群头像URL';
COMMENT ON COLUMN im_group.description  IS '群公告/简介';
COMMENT ON COLUMN im_group.owner_id     IS '群主 im_user.id (Snowflake)';
COMMENT ON COLUMN im_group.max_members  IS '群成员上限';
COMMENT ON COLUMN im_group.created_at   IS '创建时间 (Unix毫秒)';
COMMENT ON COLUMN im_group.updated_at   IS '更新时间 (Unix毫秒)';


-- 3. 单聊消息表（按 created_at 按月 RANGE 分区，支持分区裁剪与 DETACH/DROP 冷数据归档）
--    id  : 雪花ID，服务端生成，与分区键 created_at 组成复合主键
--    seq : seqsvr 收件人同步版本号，写扩散信箱维度单调递增
--    content : 文本消息存原文，图片/视频/文件存资源对象 key JSON
CREATE TABLE IF NOT EXISTS im_message_c2c (
    id              BIGINT       NOT NULL,           -- 雪花ID (服务端生成)
    sender_id       BIGINT       NOT NULL,           -- 发送者 ID (im_user.id)
    recipient_id    BIGINT       NOT NULL,           -- 接收者 ID (im_user.id)
    conversation_id VARCHAR(48)  NOT NULL,           -- 会话ID (min_id:max_id 格式, 如 "337432242848534528:337432242848534529")
    msg_type        SMALLINT     NOT NULL,           -- 1=text, 2=image, 3=voice, 4=video, 5=file, 6=emoji, 7=system
    content         TEXT,                            -- 文本内容或资源链接
    seq             BIGINT       NOT NULL,           -- seqsvr 收件人同步版本号 (写扩散信箱递增序号)
    status          SMALLINT     NOT NULL DEFAULT 0, -- 0=已发送, 1=已送达, 2=已读
    created_at      BIGINT       NOT NULL,           -- 创建时间 (Unix毫秒，分区键)
    client_msg_id   BIGINT       NOT NULL,           -- 客户端消息 ID (发送端生成, 重试幂等去重)
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

COMMENT ON TABLE  im_message_c2c              IS '单聊消息表 (按月 RANGE 分区)';
COMMENT ON COLUMN im_message_c2c.id           IS '雪花ID (服务端生成)';
COMMENT ON COLUMN im_message_c2c.sender_id    IS '发送者 im_user.id';
COMMENT ON COLUMN im_message_c2c.recipient_id    IS '接收者 im_user.id';
COMMENT ON COLUMN im_message_c2c.conversation_id IS '会话ID (min_id:max_id, 如 123:456)';
COMMENT ON COLUMN im_message_c2c.msg_type        IS '1=text, 2=image, 3=voice, 4=video, 5=file, 6=emoji, 7=system';
COMMENT ON COLUMN im_message_c2c.content      IS '文本内容或资源链接 (文本直接存, 图片/视频/文件存URL)';
COMMENT ON COLUMN im_message_c2c.seq          IS 'seqsvr 收件人同步版本号（写扩散信箱递增序号，收件人维度）；会话内排序请用 created_at';
COMMENT ON COLUMN im_message_c2c.status       IS '0=已发送, 1=已送达, 2=已读';
COMMENT ON COLUMN im_message_c2c.created_at   IS '创建时间 (Unix毫秒，分区键)';
COMMENT ON COLUMN im_message_c2c.client_msg_id IS '客户端消息 ID (发送端生成, 配合 im_message_c2c_dedup 实现跨月原子幂等)';

-- 3b. 单聊消息重试幂等去重表（PostgreSQL 分区表唯一约束必须含分区键 created_at，
--     单独拆出紧凑去重表确保跨秒/跨月客户端重试仍能按 (sender_id, client_msg_id) 原子幂等，
--     同时记录 created_at 让回查直接命中单个月分区）
CREATE TABLE IF NOT EXISTS im_message_c2c_dedup (
    sender_id     BIGINT NOT NULL,
    client_msg_id BIGINT NOT NULL,
    message_id    BIGINT NOT NULL,
    created_at    BIGINT NOT NULL,
    PRIMARY KEY (sender_id, client_msg_id)
);

CREATE INDEX IF NOT EXISTS idx_c2c_dedup_created_at ON im_message_c2c_dedup (created_at);

-- 自动预建当月及未来 months_ahead 个月的 RANGE 分区 + DEFAULT 兜底分区
CREATE OR REPLACE FUNCTION pomelo_ensure_c2c_partitions(months_ahead INT DEFAULT 6)
RETURNS VOID AS $$
DECLARE
    m INT;
    start_ts TIMESTAMPTZ;
    end_ts TIMESTAMPTZ;
    start_ms BIGINT;
    end_ms BIGINT;
    part_name TEXT;
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_class c
        JOIN pg_partitioned_table pt ON pt.partrelid = c.oid
        WHERE c.relname = 'im_message_c2c' AND pt.partstrat = 'r'
    ) THEN
        RAISE NOTICE 'im_message_c2c 尚未切换为 RANGE 分区，请先执行 db/migrations/2026-12-18-c2c-range-partition.sql';
        RETURN;
    END IF;

    EXECUTE 'CREATE TABLE IF NOT EXISTS im_message_c2c_default PARTITION OF im_message_c2c DEFAULT';

    FOR m IN -1..GREATEST(0, months_ahead) LOOP
        start_ts := date_trunc('month', now() AT TIME ZONE 'UTC') + make_interval(months => m);
        end_ts := start_ts + interval '1 month';
        start_ms := (EXTRACT(EPOCH FROM start_ts) * 1000)::BIGINT;
        end_ms := (EXTRACT(EPOCH FROM end_ts) * 1000)::BIGINT;
        part_name := 'im_message_c2c_' || to_char(start_ts, 'YYYYMM');
        IF to_regclass(part_name) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I PARTITION OF im_message_c2c FOR VALUES FROM (%s) TO (%s)',
                part_name, start_ms, end_ms
            );
        END IF;
    END LOOP;
END;
$$ LANGUAGE plpgsql;

SELECT pomelo_ensure_c2c_partitions(6);

-- 会话维度查询索引（双向会话，按 conversation_id + created_at DESC + id DESC 排序，配合 created_at 分区裁剪）
CREATE INDEX IF NOT EXISTS idx_c2c_conversation ON im_message_c2c (conversation_id, created_at DESC, id DESC);
-- 全量同步拉取索引（含已读，供换机/重装按 seq 增量恢复）
CREATE INDEX IF NOT EXISTS idx_c2c_recipient_seq ON im_message_c2c (recipient_id, seq);
-- 未读/待处理拉取与未读计数部分索引（status < 2）
CREATE INDEX IF NOT EXISTS idx_c2c_recipient_pending ON im_message_c2c (recipient_id, seq) WHERE status < 2;
-- BRIN 索引：全局时间范围扫描，体积极小
CREATE INDEX IF NOT EXISTS idx_c2c_created_at_brin ON im_message_c2c USING BRIN (created_at);


-- 4. 群聊消息表
--    group_id: im_group.id (Snowflake)
CREATE TABLE IF NOT EXISTS im_message_group (
    id         BIGINT       NOT NULL,             -- 雪花ID (客户端生成)
    sender_id  BIGINT       NOT NULL,             -- 发送者 im_user.id
    group_id   BIGINT       NOT NULL,             -- im_group.id (雪花ID 内部主键)
    msg_type   SMALLINT     NOT NULL,             -- 1=text, 2=image, 3=voice, 4=video, 5=file, 6=emoji, 7=system
    content    TEXT,                              -- 文本内容或资源链接
    ext        TEXT,                              -- 客户端扩展元数据 JSON（如 @ 提及 mentioned_user_ids）
    seq        BIGINT       NOT NULL,             -- 群同步版本号
    created_at BIGINT       NOT NULL,             -- 创建时间 (Unix毫秒)
    client_msg_id BIGINT    NOT NULL,             -- 客户端消息 ID (发送端生成, 重试幂等去重)
    PRIMARY KEY (id, group_id),
    -- 幂等唯一键：分区键 group_id 包含于约束内，按群哈希同时让群维度查询获得分区裁剪
    CONSTRAINT uq_group_client_msg UNIQUE (group_id, sender_id, client_msg_id)
) PARTITION BY HASH (group_id);

COMMENT ON TABLE  im_message_group             IS '群聊消息表 (HASH分区)';
COMMENT ON COLUMN im_message_group.id          IS '雪花ID (客户端生成)';
COMMENT ON COLUMN im_message_group.sender_id   IS '发送者ID';
COMMENT ON COLUMN im_message_group.group_id    IS 'im_group.id (雪花ID 内部主键)';
COMMENT ON COLUMN im_message_group.msg_type    IS '1=text, 2=image, 3=voice, 4=video, 5=file, 6=emoji, 7=system';
COMMENT ON COLUMN im_message_group.content     IS '文本内容或资源链接 (文本直接存, 图片/视频/文件存URL)';
COMMENT ON COLUMN im_message_group.seq         IS 'seqsvr 群同步版本号（群维度单调递增，配合 last_read_seq 计算群已读）';
COMMENT ON COLUMN im_message_group.created_at  IS '创建时间 (Unix毫秒)';

CREATE TABLE IF NOT EXISTS im_message_group_p0 PARTITION OF im_message_group FOR VALUES WITH (modulus 4, remainder 0);
CREATE TABLE IF NOT EXISTS im_message_group_p1 PARTITION OF im_message_group FOR VALUES WITH (modulus 4, remainder 1);
CREATE TABLE IF NOT EXISTS im_message_group_p2 PARTITION OF im_message_group FOR VALUES WITH (modulus 4, remainder 2);
CREATE TABLE IF NOT EXISTS im_message_group_p3 PARTITION OF im_message_group FOR VALUES WITH (modulus 4, remainder 3);

CREATE INDEX IF NOT EXISTS idx_group_conversation ON im_message_group (group_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_group_created_at_brin ON im_message_group USING BRIN (created_at);
CREATE INDEX IF NOT EXISTS idx_group_seq ON im_message_group (seq);


-- 5. 群组成员表
--    id: 雪花ID，成员关系主键
--    group_id: im_group.id (Snowflake)
--    user_id: im_user.id (雪花ID)，内部引用
CREATE TABLE IF NOT EXISTS im_group_member (
    id            BIGINT       NOT NULL,                -- 雪花ID (服务端生成)
    group_id      BIGINT       NOT NULL,                -- im_group.id (雪花ID 内部主键)
    user_id       BIGINT       NOT NULL,                -- im_user.id (雪花ID)
    role          SMALLINT     NOT NULL DEFAULT 0,      -- 0=成员, 1=管理员, 2=群主
    last_read_seq BIGINT       NOT NULL DEFAULT 0,      -- 已读游标
    muted_until   BIGINT       NOT NULL DEFAULT 0,      -- 禁言截止时间戳 (Unix毫秒)，0=未禁言
    joined_at     BIGINT       NOT NULL,
    PRIMARY KEY (id),
    UNIQUE (group_id, user_id)
);

COMMENT ON TABLE  im_group_member              IS '群组成员表';
COMMENT ON COLUMN im_group_member.id            IS '雪花ID (服务端生成)';
COMMENT ON COLUMN im_group_member.group_id      IS 'im_group.id (雪花ID 内部主键)';
COMMENT ON COLUMN im_group_member.user_id       IS 'im_user.id (雪花ID)';
COMMENT ON COLUMN im_group_member.role          IS '0=成员, 1=管理员, 2=群主';
COMMENT ON COLUMN im_group_member.last_read_seq IS '已读游标 — 该成员在此群读到的最后一条消息 seq';
COMMENT ON COLUMN im_group_member.muted_until   IS '禁言截止时间戳 (Unix毫秒)，0=未禁言';
COMMENT ON COLUMN im_group_member.joined_at     IS '加入时间 (Unix毫秒)';

CREATE INDEX IF NOT EXISTS idx_group_member_user ON im_group_member (user_id);


-- 6. 好友关系表
CREATE TABLE IF NOT EXISTS im_friend (
    user_id    BIGINT    NOT NULL,              -- 用户 im_user.id
    friend_id  BIGINT    NOT NULL,              -- 好友 im_user.id
    status     SMALLINT  NOT NULL DEFAULT 0,   -- 0=待接受, 1=已接受
    created_at BIGINT    NOT NULL,
    PRIMARY KEY (user_id, friend_id)
);

COMMENT ON TABLE  im_friend             IS '好友关系表';
COMMENT ON COLUMN im_friend.user_id     IS '用户 im_user.id';
COMMENT ON COLUMN im_friend.friend_id   IS '好友 im_user.id';
COMMENT ON COLUMN im_friend.status      IS '0=待接受, 1=已接受';
COMMENT ON COLUMN im_friend.created_at  IS '创建时间 (Unix毫秒)';

CREATE INDEX IF NOT EXISTS idx_friend_user ON im_friend (user_id);


-- 7. 音视频通话记录表
CREATE TABLE IF NOT EXISTS im_call (
    id           TEXT      PRIMARY KEY,          -- callId（snowflake-随机后缀，与 Redis 态/房间名互证）
    room         TEXT      NOT NULL,             -- LiveKit 房间名
    caller_id    BIGINT    NOT NULL,             -- 主叫 im_user.id
    callee_id    BIGINT    NOT NULL,             -- 首位被叫 im_user.id（群聊通话的全部参与方见 participants）
    participants TEXT      NOT NULL DEFAULT '',  -- 全部参与方 ID（逗号拼接，主叫在前）
    media_type   SMALLINT  NOT NULL DEFAULT 0,   -- 0=音频, 1=视频
    state        SMALLINT  NOT NULL DEFAULT 0,   -- 0=振铃中, 1=接通, 2=已结束
    created_at   BIGINT    NOT NULL,             -- 发起时间 (Unix毫秒)
    answered_at  BIGINT,                         -- 接通时间 (Unix毫秒)
    ended_at     BIGINT,                         -- 结束时间 (Unix毫秒)
    end_reason   SMALLINT                        -- 结束原因 (CallEndReason 枚举值)
);

-- 既有库升级：im_call 增加群聊通话参与方列（新库由上面的建表语句直接带上）
ALTER TABLE im_call ADD COLUMN IF NOT EXISTS participants TEXT NOT NULL DEFAULT '';

COMMENT ON TABLE  im_call              IS '音视频通话记录表';
COMMENT ON COLUMN im_call.media_type   IS '0=音频, 1=视频';
COMMENT ON COLUMN im_call.state        IS '0=振铃中, 1=接通, 2=已结束';
COMMENT ON COLUMN im_call.end_reason   IS '1=取消 2=拒绝 3=挂断 4=忙线 5=超时 6=对端掉线';

CREATE INDEX IF NOT EXISTS idx_im_call_caller ON im_call (caller_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_im_call_callee ON im_call (callee_id, created_at DESC);

-- 2026-09-20 用户资料增强：个性签名
ALTER TABLE im_user ADD COLUMN IF NOT EXISTS signature VARCHAR(128) NOT NULL DEFAULT '';

-- 2026-09-20 @ 提及元数据：群消息扩展字段
ALTER TABLE im_message_group ADD COLUMN IF NOT EXISTS ext TEXT;

-- 2026-09-22 找回密码：邮箱列（可空；唯一索引只约束非空非空串，避免历史空值冲突）
ALTER TABLE im_user ADD COLUMN IF NOT EXISTS email VARCHAR(128);
COMMENT ON COLUMN im_user.email IS '邮箱（找回密码验证码收件地址，可空）';
CREATE UNIQUE INDEX IF NOT EXISTS idx_user_email ON im_user (email) WHERE email IS NOT NULL AND email <> '';

-- 系统动态配置表（管理端热更新 AI Token 与 OSS 地址等，优先级高于 config.yaml）
CREATE TABLE IF NOT EXISTS im_system_config (
    config_key   VARCHAR(128) PRIMARY KEY,
    config_value TEXT         NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_by   BIGINT
);
