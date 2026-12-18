package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import com.github.moxib.pomelo.proto.pull.PullProto;
import io.vertx.core.Future;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PULL_REQ_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PullServiceSyncPullTest {

  @Test
  void routesIncludeReadToPullSinceSeqAndIncludesStatusExt() throws Exception {
    AtomicBoolean pendingCalled = new AtomicBoolean(false);
    AtomicBoolean sinceSeqCalled = new AtomicBoolean(false);
    MessageRecord readMsg = MessageRecord.builder()
      .id(10L).senderId(2L).recipientId(1L).conversationId("1:2")
      .msgType(1).content("already-read").seq(5L).status(2).createdAt(1000L).build();

    MessageRepository repo = new MessageRepository() {
      @Override public Future<Boolean> save(MessageRecord r) { return Future.succeededFuture(true); }
      @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> ids, int s) { return Future.succeededFuture(); }
      @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) {
        pendingCalled.set(true);
        return Future.succeededFuture(List.of());
      }
      @Override public Future<List<MessageRecord>> pullSinceSeq(long recipientId, long sinceSeq, int limit) {
        sinceSeqCalled.set(true);
        return Future.succeededFuture(List.of(readMsg));
      }
      @Override public Future<MessageRecord> findById(long id) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> ids) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findBySenderAndClientMsgId(long s, long c) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> pullConversation(String c, long bt, long bi, int l) { return Future.succeededFuture(List.of()); }
      @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) { return Future.succeededFuture(Map.of()); }
    };

    PullService service = new PullService(repo, (t, c) -> c);

    // 默认 include_read 未传 → 走 pullPending
    ImMessage defaultReq = ImMessage.builder()
      .cmd(CMD_PULL_REQ_VALUE)
      .varHeaders(Map.of("userId", "1"))
      .body(PullProto.PullReq.newBuilder().setSeq(0).setLimit(10).build().toByteArray())
      .build();
    service.process(defaultReq).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertTrue(pendingCalled.get());
    assertFalse(sinceSeqCalled.get());

    // include_read=true → 走 pullSinceSeq 并透传 ext.status
    pendingCalled.set(false);
    ImMessage syncReq = ImMessage.builder()
      .cmd(CMD_PULL_REQ_VALUE)
      .varHeaders(Map.of("userId", "1"))
      .body(PullProto.PullReq.newBuilder().setSeq(0).setLimit(10).setIncludeRead(true).build().toByteArray())
      .build();
    ImMessage syncRespMsg = service.process(syncReq).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertTrue(sinceSeqCalled.get());
    assertFalse(pendingCalled.get());

    PullProto.PullResp resp = PullProto.PullResp.parseFrom(syncRespMsg.getBody());
    assertEquals(1, resp.getMessagesCount());
    assertEquals("2", resp.getMessages(0).getExtOrThrow("status"));
  }
}
