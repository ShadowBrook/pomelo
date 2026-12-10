package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.codec.ProtobufCodec;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.infrastructure.InMemoryStreamStateStore;
import com.github.moxib.pomelo.logic.infrastructure.MessageRepository;
import com.github.moxib.pomelo.logic.infrastructure.StreamStateStore;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.StreamExpectation;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import com.github.moxib.pomelo.model.PushEnvelope;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * StreamService 流式回复通路测试。
 * 覆盖设计文档（docs/2026-09-03-llm-stream-message-design.md）阶段一验收点：
 * 分片只推不存、finish 恰落一条且带有效收件人 seq、离线收尾只落库不推、
 * bot 白名单与流归属双重校验、累计超限作废、finish 幂等重试。
 */
@DisplayName("StreamService 流式通路测试")
class StreamServiceTest {

  private static final long BOT_ID = 200L;
  private static final long USER_ID = 100L;
  private static final long OTHER_USER_ID = 300L;

  private Vertx vertx;
  private InMemoryStreamStateStore stateStore;
  private RecordingRepo repo;
  private List<PushEnvelope> pushed;
  private AtomicLong capturedSeqUserId;
  private StreamService service;

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
    stateStore = new InMemoryStreamStateStore();
    repo = new RecordingRepo();
    pushed = new CopyOnWriteArrayList<>();
    capturedSeqUserId = new AtomicLong(-1);
    service = new StreamService(capturingPush(), repo, seqStub(),
      new SnowflakeIdGenerator(1), stateStore, new StreamConfig(Set.of(BOT_ID), 64, 32, 600_000));
  }

  @AfterEach
  void tearDown() {
    if (vertx != null) {
      CountDownLatch latch = new CountDownLatch(1);
      vertx.close().onComplete(ar -> latch.countDown());
      try {
        latch.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private PushRouter capturingPush() {
    return new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        pushed.add(env);
      }
    };
  }

  private SeqClientService seqStub() {
    return new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) {
        capturedSeqUserId.set(id);
        return Future.succeededFuture(77L);
      }
    };
  }

  /** MessageRepository 记录型 stub：saveIdempotent 可配置为冲突（返回 false） */
  private static final class RecordingRepo implements MessageRepository {
    final List<MessageRecord> idempotentSaves = new CopyOnWriteArrayList<>();
    volatile boolean idempotentConflict;
    volatile MessageRecord existingOnLookup;

    @Override public Future<Boolean> save(MessageRecord record) { return Future.succeededFuture(true); }

    @Override
    public Future<Boolean> saveIdempotent(MessageRecord record) {
      idempotentSaves.add(record);
      return Future.succeededFuture(!idempotentConflict);
    }

    @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> messageIds, int newStatus) { return Future.succeededFuture(); }
    @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) { return Future.succeededFuture(List.of()); }
    @Override public Future<MessageRecord> findById(long messageId) { return Future.succeededFuture(null); }
    @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> messageIds) { return Future.succeededFuture(List.of()); }

    @Override
    public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) {
      return Future.succeededFuture(existingOnLookup);
    }

    @Override public Future<List<MessageRecord>> pullConversation(String conversationId, long beforeTime, long beforeId, int limit) { return Future.succeededFuture(List.of()); }
    @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) { return Future.succeededFuture(Map.of()); }
  }

  private static ImMessage publishReq(long senderId, long streamId, long recipientId,
                                      int seqNo, String delta, String fullText, boolean finish) {
    return publishReq(senderId, streamId, recipientId, seqNo, delta, fullText, finish,
      StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE, 0);
  }

  private static ImMessage publishReq(long senderId, long streamId, long recipientId,
                                      int seqNo, String delta, String fullText, boolean finish,
                                      int kind, int msgType) {
    StreamProto.StreamChunk chunk = StreamProto.StreamChunk.newBuilder()
      .setStreamId(streamId)
      .setSenderId(senderId)
      .setRecipientId(recipientId)
      .setSeqNo(seqNo)
      .setDelta(delta == null ? "" : delta)
      .setFullText(fullText == null ? "" : fullText)
      .setFinish(finish)
      .setKindValue(kind)
      .setMsgType(msgType)
      .build();
    byte[] body = StreamProto.StreamPublishReq.newBuilder().setChunk(chunk).build().toByteArray();
    Map<String, String> headers = new HashMap<>();
    headers.put("userId", String.valueOf(senderId));
    return ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CMD_STREAM_PUBLISH_REQ_VALUE)
      .messageId("sp-1")
      .body(body)
      .varHeaders(headers)
      .build();
  }

  /** 处理请求并返回响应（finish/delta 统一按 StreamPublishResp 形状读 code/seq） */
  private static StreamProto.StreamPublishResp processAndWait(StreamService svc, ImMessage req) throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<ImMessage> resp = new AtomicReference<>();
    svc.process(req).onComplete(ar -> {
      if (ar.succeeded()) {
        resp.set(ar.result());
      }
      done.countDown();
    });
    assertTrue(done.await(10, TimeUnit.SECONDS), "process 应完成");
    assertNotNull(resp.get(), "process 应成功返回响应");
    return StreamProto.StreamPublishResp.parseFrom(resp.get().getBody());
  }

  private long givenRegisteredStream(long botId, long userId) throws Exception {
    Long streamId = service.prepareStream(userId, botId)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertNotEquals(0L, streamId, "bot 目标应登记成功");
    return streamId;
  }

  @Test
  @DisplayName("prepareStream：bot 目标登记成功并可查回，普通用户返回 0")
  void prepareStreamRegistersExpectedStream() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamStateStore store = stateStore;
    StreamExpectation expectation = store.get(streamId)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertNotNull(expectation, "登记应可查回");
    assertEquals(BOT_ID, expectation.botId());
    assertEquals(USER_ID, expectation.recipientId());

    Long none = service.prepareStream(USER_ID, OTHER_USER_ID)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertEquals(0L, none, "非 bot 目标不应登记流");
  }

  @Test
  @DisplayName("非白名单账号上行分片被拒绝：UNAUTHORIZED 且不推送不落库")
  void nonBotPublishIsRejected() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(USER_ID, streamId, USER_ID, 0, "hello", null, false));

    assertEquals(401, resp.getCode());
    assertTrue(pushed.isEmpty(), "拒绝的分片不应转推");
    assertTrue(repo.idempotentSaves.isEmpty(), "拒绝的分片不应落库");
  }

  @Test
  @DisplayName("未登记/已过期的 stream_id 拒绝：NOT_FOUND")
  void unknownStreamIsRejected() throws Exception {
    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, 999999L, USER_ID, 0, "hello", null, false));

    assertEquals(404, resp.getCode());
    assertTrue(pushed.isEmpty());
  }

  @Test
  @DisplayName("delta 分片：按服务端身份重建转推目标用户，不取 seq 不落库")
  void deltaIsPushedTransiently() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 3, "增量", null, false));

    assertEquals(0, resp.getCode());
    assertEquals(1, pushed.size(), "delta 只推目标用户一份");
    PushEnvelope env = pushed.get(0);
    assertEquals(CMD_STREAM_NOTIFY_VALUE, env.getCmd());
    assertEquals(String.valueOf(USER_ID), env.getTargetUserId());

    // bot 伪造 senderId=999 也必须被服务端会话身份覆写
    StreamProto.StreamChunk notify = StreamProto.StreamChunk.parseFrom(env.getBody());
    assertEquals(streamId, notify.getStreamId());
    assertEquals(BOT_ID, notify.getSenderId(), "notify senderId 必须是登记的 bot");
    assertEquals(USER_ID, notify.getRecipientId());
    assertEquals(3, notify.getSeqNo());
    assertEquals("增量", notify.getDelta());
    assertFalse(notify.getFinish());
    assertTrue(notify.getCreatedAt() > 0, "created_at 由服务端覆写");

    assertEquals(-1L, capturedSeqUserId.get(), "delta 不应占用收件人 seq");
    assertTrue(repo.idempotentSaves.isEmpty(), "delta 不应落库");
  }

  @Test
  @DisplayName("分片目标用户与登记不符被拒绝")
  void mismatchedRecipientIsRejected() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, OTHER_USER_ID, 0, "hello", null, false));

    assertEquals(400, resp.getCode());
    assertTrue(pushed.isEmpty(), "归属校验失败不应转推");
  }

  @Test
  @DisplayName("累计正文超上限：分片拒绝且整条流作废（后续上行 NOT_FOUND）")
  void oversizeStreamIsInvalidated() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    // 上限 32 字节：第一条 20 字节通过，第二条累计超限
    StreamProto.StreamPublishResp first = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 0, "x".repeat(20), null, false));
    assertEquals(0, first.getCode());

    StreamProto.StreamPublishResp second = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 1, "y".repeat(20), null, false));
    assertEquals(400, second.getCode());

    StreamProto.StreamPublishResp third = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 2, "z", null, false));
    assertEquals(404, third.getCode(), "作废后的流不应再受理");
    assertTrue(repo.idempotentSaves.isEmpty(), "作废的流不应收尾落库");
  }

  @Test
  @DisplayName("finish 收尾：恰落一条（id=clientMsgId=streamId、seq 取收件人）且不推送")
  void finishPersistsExactlyOneMessageWithoutPush() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 1, null, "完整回复", true));

    assertEquals(0, resp.getCode());
    assertEquals(77L, resp.getSeq(), "响应应回填收件人信箱 seq");
    assertTrue(resp.hasSeq());

    assertEquals(1, repo.idempotentSaves.size(), "finish 应恰落一条");
    MessageRecord record = repo.idempotentSaves.get(0);
    assertEquals(streamId, record.getId(), "messageId 必须是预下发的 stream_id");
    assertEquals(streamId, record.getClientMsgId(), "幂等键复用 stream_id 支持重试");
    assertEquals(BOT_ID, record.getSenderId());
    assertEquals(USER_ID, record.getRecipientId());
    assertEquals(77L, record.getSeq());
    assertEquals("完整回复", record.getContent());
    assertEquals(USER_ID, capturedSeqUserId.get(), "seq 必须取自收件人信箱");

    assertTrue(pushed.isEmpty(), "收尾落库不补推 C2C_NOTIFY/分片");
  }

  @Test
  @DisplayName("finish 幂等重试：命中后查回原消息返回原 seq，登记清理且不重复落库")
  void finishRetryReturnsOriginalSeq() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);
    repo.idempotentConflict = true;
    repo.existingOnLookup = MessageRecord.builder()
      .id(streamId).senderId(BOT_ID).recipientId(USER_ID)
      .conversationId("100:200").msgType(1).content("旧内容")
      .seq(55L).status(0).createdAt(1L).clientMsgId(streamId)
      .build();

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 1, null, "重试内容", true));

    assertEquals(0, resp.getCode());
    assertEquals(55L, resp.getSeq(), "重试应返回原消息 seq 而非新取的 seq");
    assertNull(stateStore.get(streamId)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS), "登记应被清理");
  }

  @Test
  @DisplayName("finish 失败（seq 取号失败）：返回错误且登记保留可重试")
  void finishFailureKeepsRegistrationForRetry() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);
    StreamService failing = new StreamService(capturingPush(), repo,
      new SeqClientService(vertx) {
        @Override
        public Future<Long> fetchNextSequence(long id) {
          return Future.failedFuture("seqsvr 不可用");
        }
      }, new SnowflakeIdGenerator(1), stateStore, new StreamConfig(Set.of(BOT_ID), 64, 32, 600_000));

    StreamProto.StreamPublishResp resp = processAndWait(failing,
      publishReq(BOT_ID, streamId, USER_ID, 1, null, "完整回复", true));

    assertEquals(500, resp.getCode());
    assertTrue(repo.idempotentSaves.isEmpty(), "落库不应发生");
    assertNotNull(stateStore.get(streamId)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS), "登记应保留供重试");
    assertTrue(pushed.isEmpty());
  }

  @Test
  @DisplayName("新增 cmd 均已在 ProtobufCodec 静态注册表注册")
  void streamCmdsAreCodecRegistered() {
    assertDoesNotThrow(() -> ProtobufCodec.getCodec(CMD_STREAM_PUBLISH_REQ_VALUE));
    assertDoesNotThrow(() -> ProtobufCodec.getCodec(CMD_STREAM_PUBLISH_RESP_VALUE));
    assertDoesNotThrow(() -> ProtobufCodec.getCodec(CMD_STREAM_NOTIFY_VALUE));
  }

  @Test
  @DisplayName("思考分片（kind=REASONING）与 msg_type 重建转推时透传")
  void kindAndMsgTypeAreForwardedInNotify() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 0, "思考增量", null, false,
        StreamProto.ContentKind.CONTENT_KIND_REASONING_VALUE,
        com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE));

    assertEquals(0, resp.getCode());
    assertEquals(1, pushed.size());
    StreamProto.StreamChunk notify = StreamProto.StreamChunk.parseFrom(pushed.get(0).getBody());
    assertEquals(StreamProto.ContentKind.CONTENT_KIND_REASONING, notify.getKind());
    assertEquals(com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE,
      notify.getMsgType());
    assertTrue(repo.idempotentSaves.isEmpty(), "思考分片同样不落库");
  }

  @Test
  @DisplayName("finish 按上行 msg_type 落库；白名单外的值回退 TEXT")
  void finishPersistsWithDeclaredMsgType() throws Exception {
    long markdownStream = givenRegisteredStream(BOT_ID, USER_ID);
    processAndWait(service,
      publishReq(BOT_ID, markdownStream, USER_ID, 1, null, "# 标题", true, 0,
        com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE));
    assertEquals(com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE,
      repo.idempotentSaves.get(0).getMsgType(), "MARKDOWN 应随流落库");

    long bogusStream = givenRegisteredStream(BOT_ID, USER_ID);
    processAndWait(service,
      publishReq(BOT_ID, bogusStream, USER_ID, 1, null, "正文", true, 0,
        2));
    assertEquals(com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_TEXT_VALUE,
      repo.idempotentSaves.get(1).getMsgType(), "白名单外的 msg_type 回退 TEXT");
  }

  @Test
  @DisplayName("空 full_text 收尾被拒绝：不落库（纯思考流没有正文可落）")
  void emptyFullTextFinishIsRejected() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 1, null, "", true));

    assertEquals(400, resp.getCode());
    assertTrue(repo.idempotentSaves.isEmpty(), "不应落空消息");
    assertTrue(pushed.isEmpty());
  }

  @Test
  @DisplayName("流已被服务端代答抢先认领时，拒绝迟到恢复的 bot 上行（返回 404 使其立即停发）")
  void rejectsBotPublishWhenStreamAlreadyClaimedByServerFallback() throws Exception {
    long streamId = givenRegisteredStream(BOT_ID, USER_ID);
    stateStore.tryClaim(streamId, StreamStateStore.OWNER_SERVER)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

    StreamProto.StreamPublishResp resp = processAndWait(service,
      publishReq(BOT_ID, streamId, USER_ID, 0, "迟到分片", null, false));

    assertEquals(404, resp.getCode(), "返回 NOT_FOUND 使 bot StreamSession 立即终止本条流");
    assertTrue(pushed.isEmpty(), "已被服务端接管的流不应再转推 bot 分片");
  }
}
