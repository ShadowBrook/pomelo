package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import io.vertx.core.Future;

import java.util.List;
import java.util.Map;

/**
 * 消息持久化仓库接口（数据层）。
 * 所有用户标识均使用 im_user.id (BIGINT Snowflake)。
 * 涉及消息归属的查询/更新一律带 recipientId 条件做纵深防御，
 * 避免 service 层身份判断遗漏时造成越权读写。
 */
public interface MessageRepository {

  /** 保存单聊消息，返回 true=新插入，false=冲突已存在（幂等） */
  Future<Boolean> save(MessageRecord record);

  /**
   * 幂等保存（流式收尾专用）：finish 重试会携带同一 stream_id（即消息主键），
   * 与 {@link #save} 按 (sender_id, client_msg_id) 幂等不同，这里任意唯一约束
   * （主键或幂等键）冲突都视为重复插入跳过。测试 stub 可沿用 save 行为；
   * 真实实现必须覆盖以获得正确的冲突语义。
   */
  default Future<Boolean> saveIdempotent(MessageRecord record) {
    return save(record);
  }

  /**
   * 批量更新消息状态，ACK 场景使用。
   * 仅允许收件人操作自己的消息（WHERE recipient_id），使用 WHERE status < newStatus 防止降级。
   */
  Future<Void> batchUpdateStatus(long recipientId, List<Long> messageIds, int newStatus);

  /** 拉取待处理消息（status < 2）。按接收方 im_user.id 查询 */
  Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit);

  /**
   * 按 seq 全量增量同步拉取（包含已读消息 status=2），供换机/重装恢复历史。
   * 单条消息是否已读由调用方根据 {@link MessageRecord#getStatus()} 区分，不再与同步拉取耦合。
   */
  default Future<List<MessageRecord>> pullSinceSeq(long recipientId, long sinceSeq, int limit) {
    return pullPending(recipientId, sinceSeq, limit);
  }

  /** 统计收件人未读消息数（status < 2），与同步拉取解耦 */
  default Future<Long> countUnread(long recipientId) {
    return Future.succeededFuture(0L);
  }

  /** 按 messageId 查询消息 */
  Future<MessageRecord> findById(long messageId);

  /** 按 messageId 列表批量查询，仅返回属于 recipientId 的消息 */
  Future<List<MessageRecord>> findByIds(long recipientId, List<Long> messageIds);

  /** 按 (senderId, clientMsgId) 查询已有消息，用于客户端重试幂等 */
  Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId);

  /**
   * 拉取会话历史消息（双向，按 conversation_id 倒序分页）。
   * 游标为 (beforeTime, beforeId) = 已拥有最旧一条的 created_at 与 id；与游标同毫秒的消息靠 id 决胜回退。
   */
  Future<List<MessageRecord>> pullConversation(String conversationId, long beforeTime, long beforeId, int limit);

  /** 按 im_user.id 列表批量查询用户信息，返回 id → UserIdInfo 映射（userId 为 Snowflake 字符串） */
  Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids);
}
