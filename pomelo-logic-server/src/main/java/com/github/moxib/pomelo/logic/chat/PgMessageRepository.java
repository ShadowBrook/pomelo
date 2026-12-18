package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.logic.shared.PgPoolFactory;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 基于 PostgreSQL 的 MessageRepository 实现。
 * sender_id / recipient_id 使用 im_user.id (BIGINT Snowflake)。
 * 归属类查询/更新一律带 recipient_id 条件（纵深防御）。
 */
public class PgMessageRepository implements MessageRepository {

  private static final Logger LOG = LoggerFactory.getLogger(PgMessageRepository.class);

  // RANGE(created_at) 分区表唯一约束必须含分区键，客户端重试会携带新的 created_at，
  // 因此通过 im_message_c2c_dedup 在同一 CTE 内先占 (sender_id, client_msg_id) 去重键再落消息表。
  private static final String SAVE_SQL = """
    WITH dedup AS (
      INSERT INTO im_message_c2c_dedup (sender_id, client_msg_id, message_id, created_at)
      VALUES ($2, $10, $1, $9)
      ON CONFLICT (sender_id, client_msg_id) DO NOTHING
      RETURNING 1
    )
    INSERT INTO im_message_c2c (id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at, client_msg_id)
    SELECT $1, $2, $3, $4, $5, $6, $7, $8, $9, $10
    FROM dedup
    ON CONFLICT (id, created_at) DO NOTHING
    """;

  // 流式收尾幂等：finish 重试携带同一 stream_id（消息主键）与 client_msg_id，
  // 同样通过 dedup CTE + ON CONFLICT DO NOTHING 保证任意唯一约束冲突都跳过。
  private static final String SAVE_IDEMPOTENT_SQL = SAVE_SQL;

  private static final String BATCH_UPDATE_STATUS_SQL = """
    UPDATE im_message_c2c SET status = $1 WHERE id = ANY($2) AND recipient_id = $3 AND status < $1
    """;

  private static final String PULL_PENDING_SQL = """
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at
    FROM im_message_c2c WHERE recipient_id = $1 AND seq > $2 AND status < 2 ORDER BY seq LIMIT $3
    """;

  // 全量同步拉取（含已读 status=2），供换机/重装按 seq 恢复历史，与未读过滤解耦
  private static final String PULL_SINCE_SEQ_SQL = """
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at
    FROM im_message_c2c WHERE recipient_id = $1 AND seq > $2 ORDER BY seq LIMIT $3
    """;

  private static final String COUNT_UNREAD_SQL = """
    SELECT COUNT(*) AS cnt FROM im_message_c2c WHERE recipient_id = $1 AND status < 2
    """;

  private static final String FIND_BY_ID_SQL = """
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at
    FROM im_message_c2c WHERE id = $1
    """;

  private static final String FIND_BY_IDS_SQL = """
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at
    FROM im_message_c2c WHERE id = ANY($1) AND recipient_id = $2
    """;

  // 先命中 im_message_c2c_dedup 主键并带上 created_at 条件，让 PG 直接裁剪到单个月分区
  private static final String FIND_BY_SENDER_AND_CLIENT_MSG_SQL = """
    SELECT m.id, m.sender_id, m.recipient_id, m.conversation_id, m.msg_type, m.content, m.seq, m.status, m.created_at
    FROM im_message_c2c_dedup d
    JOIN im_message_c2c m ON m.id = d.message_id AND m.created_at = d.created_at
    WHERE d.sender_id = $1 AND d.client_msg_id = $2
    LIMIT 1
    """;

  // 过滤与排序使用同一组键（created_at, id）：同一毫秒内的消息靠 id 决胜回退，
  // 只按 created_at < 游标过滤会把与游标同毫秒、id 更小的消息永久跳过
  private static final String PULL_CONVERSATION_SQL = """
    SELECT id, sender_id, recipient_id, conversation_id, msg_type, content, seq, status, created_at
    FROM im_message_c2c WHERE conversation_id = $1
      AND (created_at < $2 OR (created_at = $2 AND id < $3))
    ORDER BY created_at DESC, id DESC LIMIT $4
    """;

  private static final String FIND_USER_IDS_BY_IDS_SQL = """
    SELECT id, user_name, nickname FROM im_user WHERE id = ANY($1)
    """;

  private final Pool pool;
  private final Pool readPool;

  public PgMessageRepository(Vertx vertx) {
    this(PgPoolFactory.get(vertx), PgPoolFactory.read(vertx));
  }

  /** 供测试注入连接池 */
  PgMessageRepository(Pool pool) {
    this(pool, pool);
  }

  PgMessageRepository(Pool pool, Pool readPool) {
    this.pool = pool;
    this.readPool = readPool != null ? readPool : pool;
  }

  @Override
  public Future<Boolean> save(MessageRecord record) {
    return pool.preparedQuery(SAVE_SQL)
      .execute(Tuple.of(
        record.getId(),
        record.getSenderId(),
        record.getRecipientId(),
        record.getConversationId(),
        record.getMsgType(),
        record.getContent(),
        record.getSeq(),
        record.getStatus(),
        record.getCreatedAt(),
        record.getClientMsgId()))
      .map(r -> {
        int count = r.rowCount();
        boolean inserted = count > 0;
        if (inserted) {
          LOG.debug("C2C 消息持久化: id={} seq={}", record.getId(), record.getSeq());
        } else {
          LOG.debug("C2C 消息幂等跳过: id={}", record.getId());
        }
        return inserted;
      })
      .onFailure(e -> LOG.error("C2C 消息持久化失败 id={}: {}", record.getId(), e.getMessage()));
  }

  @Override
  public Future<Boolean> saveIdempotent(MessageRecord record) {
    return pool.preparedQuery(SAVE_IDEMPOTENT_SQL)
      .execute(Tuple.of(
        record.getId(),
        record.getSenderId(),
        record.getRecipientId(),
        record.getConversationId(),
        record.getMsgType(),
        record.getContent(),
        record.getSeq(),
        record.getStatus(),
        record.getCreatedAt(),
        record.getClientMsgId()))
      .map(r -> {
        boolean inserted = r.rowCount() > 0;
        if (inserted) {
          LOG.debug("C2C 消息幂等持久化: id={} seq={}", record.getId(), record.getSeq());
        } else {
          LOG.debug("C2C 消息幂等跳过（唯一约束冲突）: id={}", record.getId());
        }
        return inserted;
      })
      .onFailure(e -> LOG.error("C2C 消息幂等持久化失败 id={}: {}", record.getId(), e.getMessage()));
  }

  @Override
  public Future<Void> batchUpdateStatus(long recipientId, List<Long> messageIds, int newStatus) {
    if (messageIds == null || messageIds.isEmpty()) {
      return Future.succeededFuture();
    }
    List<Long> sorted = messageIds.stream().distinct().sorted().collect(Collectors.toList());
    return pool.preparedQuery(BATCH_UPDATE_STATUS_SQL)
      .execute(Tuple.tuple().addInteger(newStatus).addArrayOfLong(sorted.toArray(new Long[0])).addLong(recipientId))
      .onSuccess(r -> LOG.debug("批量状态更新: recipient={} count={} status={}", recipientId, sorted.size(), newStatus))
      .onFailure(e -> LOG.error("批量状态更新失败: {}", e.getMessage()))
      .mapEmpty();
  }

  @Override
  public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) {
    return pool.preparedQuery(PULL_PENDING_SQL)
      .execute(Tuple.of(recipientId, sinceSeq, limit))
      .map(rows -> {
        List<MessageRecord> list = new ArrayList<>();
        for (Row row : rows) list.add(rowToRecord(row));
        return list;
      });
  }

  @Override
  public Future<List<MessageRecord>> pullSinceSeq(long recipientId, long sinceSeq, int limit) {
    return pool.preparedQuery(PULL_SINCE_SEQ_SQL)
      .execute(Tuple.of(recipientId, sinceSeq, limit))
      .map(rows -> {
        List<MessageRecord> list = new ArrayList<>();
        for (Row row : rows) list.add(rowToRecord(row));
        return list;
      });
  }

  @Override
  public Future<Long> countUnread(long recipientId) {
    return readPool.preparedQuery(COUNT_UNREAD_SQL)
      .execute(Tuple.of(recipientId))
      .map(rows -> rows.size() > 0 ? rows.iterator().next().getLong("cnt") : 0L);
  }

  @Override
  public Future<MessageRecord> findById(long messageId) {
    return pool.preparedQuery(FIND_BY_ID_SQL)
      .execute(Tuple.of(messageId))
      .map(rows -> rows.size() > 0 ? rowToRecord(rows.iterator().next()) : null);
  }

  @Override
  public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> messageIds) {
    if (messageIds == null || messageIds.isEmpty()) {
      return Future.succeededFuture(Collections.emptyList());
    }
    Long[] ids = messageIds.stream().distinct().sorted().toArray(Long[]::new);
    return pool.preparedQuery(FIND_BY_IDS_SQL)
      .execute(Tuple.tuple().addArrayOfLong(ids).addLong(recipientId))
      .map(rows -> {
        List<MessageRecord> list = new ArrayList<>();
        for (Row row : rows) list.add(rowToRecord(row));
        return list;
      });
  }

  @Override
  public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) {
    if (clientMsgId <= 0) {
      return Future.succeededFuture(null);
    }
    return pool.preparedQuery(FIND_BY_SENDER_AND_CLIENT_MSG_SQL)
      .execute(Tuple.of(senderId, clientMsgId))
      .map(rows -> rows.size() > 0 ? rowToRecord(rows.iterator().next()) : null);
  }

  @Override
  public Future<List<MessageRecord>> pullConversation(String conversationId, long beforeTime, long beforeId, int limit) {
    return readPool.preparedQuery(PULL_CONVERSATION_SQL)
      .execute(Tuple.of(conversationId, beforeTime == 0 ? Long.MAX_VALUE : beforeTime, beforeId, limit))
      .map(rows -> {
        List<MessageRecord> list = new ArrayList<>();
        for (Row row : rows) list.add(rowToRecord(row));
        return list;
      });
  }

  @Override
  public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return Future.succeededFuture(Collections.emptyMap());
    }
    Long[] idArray = ids.stream().distinct().toArray(Long[]::new);
    return readPool.preparedQuery(FIND_USER_IDS_BY_IDS_SQL)
      .execute(Tuple.tuple().addArrayOfLong(idArray))
      .map(rows -> {
        Map<Long, UserIdInfo> result = new HashMap<>();
        for (Row row : rows) {
          long uid = row.getLong("id");
          result.put(uid, new UserIdInfo(
            String.valueOf(uid),
            row.getString("user_name"),
            row.getString("nickname")));
        }
        return result;
      });
  }

  private MessageRecord rowToRecord(Row row) {
    return MessageRecord.builder()
      .id(row.getLong("id"))
      .senderId(row.getLong("sender_id"))
      .recipientId(row.getLong("recipient_id"))
      .conversationId(row.getString("conversation_id"))
      .msgType(row.getInteger("msg_type"))
      .content(row.getString("content"))
      .seq(row.getLong("seq"))
      .status(row.getInteger("status"))
      .createdAt(row.getLong("created_at"))
      .build();
  }
}
