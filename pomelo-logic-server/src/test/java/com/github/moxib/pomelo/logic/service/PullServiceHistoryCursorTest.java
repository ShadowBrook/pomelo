package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.infrastructure.MessageRepository;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.pull.PullProto;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 单聊历史分页游标：同一毫秒内的消息靠 id 决胜，客户端回传"上一页最旧一条"的
 * createdAt 与 id，服务端必须把两者一起交给仓储，否则同毫秒内 id 更小的消息会被永久跳过。
 */
class PullServiceHistoryCursorTest {

  private static final MessageRecord OLDEST = MessageRecord.builder()
    .id(9007199254740993L).senderId(10L).recipientId(20L).conversationId("10:20")
    .msgType(1).seq(1L).status(0).createdAt(1700000000000L).build();

  @Test
  void historyPullForwardsTimeAndIdCursorToRepository() throws Exception {
    AtomicReference<Object[]> captured = new AtomicReference<>();
    MessageRepository repo = new MessageRepository() {
      @Override public Future<Boolean> save(MessageRecord record) { return Future.succeededFuture(true); }
      @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> ids, int newStatus) { return Future.succeededFuture(); }
      @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findById(long messageId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> ids) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> pullConversation(String cid, long beforeTime, long beforeId, int limit) {
        captured.set(new Object[]{cid, beforeTime, beforeId, limit});
        return Future.succeededFuture(List.of(OLDEST));
      }
      @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) { return Future.succeededFuture(Map.of()); }
    };
    PullService service = new PullService(repo, (msgType, content) -> content);

    PullProto.PullReq body = PullProto.PullReq.newBuilder()
      .setLimit(20).setSeq(1700000000123L).setBeforeId(9007199254740993L).build();
    Map<String, String> headers = new HashMap<>();
    headers.put("userId", "20");
    headers.put("peerId", "10");
    ImMessage req = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER).version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0).cmd(CommonProto.Cmd.CMD_PULL_REQ_VALUE)
      .messageId("p-1").body(body.toByteArray()).varHeaders(headers).build();

    ImMessage resp = service.process(req).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    PullProto.PullResp pull = PullProto.PullResp.parseFrom(resp.getBody());

    assertArrayEquals(new Object[]{"10:20", 1700000000123L, 9007199254740993L, 20}, captured.get(),
      "仓储必须同时拿到时间游标与 id 游标");
    assertEquals("9007199254740993", pull.getMessages(0).getExtMap().get("id"),
      "响应必须回带消息 id，供客户端作下一页的 id 游标（不得损失精度）");
  }

  @Test
  void historyPullWithoutIdCursorFallsBackToZero() throws Exception {
    AtomicReference<Long> capturedBeforeId = new AtomicReference<>();
    MessageRepository repo = new MessageRepository() {
      @Override public Future<Boolean> save(MessageRecord record) { return Future.succeededFuture(true); }
      @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> ids, int newStatus) { return Future.succeededFuture(); }
      @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findById(long messageId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> ids) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> pullConversation(String cid, long beforeTime, long beforeId, int limit) {
        capturedBeforeId.set(beforeId);
        return Future.succeededFuture(List.of());
      }
      @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) { return Future.succeededFuture(Map.of()); }
    };
    PullService service = new PullService(repo, (msgType, content) -> content);

    PullProto.PullReq body = PullProto.PullReq.newBuilder().setLimit(20).setSeq(1700000000123L).build();
    Map<String, String> headers = new HashMap<>();
    headers.put("userId", "20");
    headers.put("peerId", "10");
    ImMessage req = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER).version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0).cmd(CommonProto.Cmd.CMD_PULL_REQ_VALUE)
      .messageId("p-2").body(body.toByteArray()).varHeaders(headers).build();

    service.process(req).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

    assertEquals(0L, capturedBeforeId.get(), "旧客户端不带 id 游标时按 0 处理（退化为纯时间游标）");
  }
}
