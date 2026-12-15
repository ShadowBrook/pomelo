package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.logic.ai.StreamConfig;
import com.github.moxib.pomelo.logic.ai.StreamService;
import com.github.moxib.pomelo.logic.media.MediaKeyGuard;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.ai.InMemoryStreamStateStore;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.proto.chat.ChatProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import com.google.protobuf.ByteString;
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
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C2CService 消息落库 seq 维度测试。
 * <p>
 * per-user 模型下，seq 是"收件人信箱"的同步版本号（写扩散），消息写进收件人信箱时
 * 应取 {@code fetchNextSequence(recipientId)}，而不是发送者的 seq。
 */
@DisplayName("C2CService seq 维度测试")
class C2CServiceTest {

  private Vertx vertx;

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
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

  /** MessageRepository 最小 stub：save 返回 true，其余返回空 */
  private static MessageRepository stubRepo() {
    return new MessageRepository() {
      @Override public Future<Boolean> save(MessageRecord record) { return Future.succeededFuture(true); }
      @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> messageIds, int newStatus) { return Future.succeededFuture(); }
      @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) {
        return Future.succeededFuture(List.of());
      }
      @Override public Future<MessageRecord> findById(long messageId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> messageIds) { return Future.succeededFuture(List.of()); }
      @Override public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) { return Future.succeededFuture(null); }
      @Override public Future<List<MessageRecord>> pullConversation(String conversationId, long beforeTime, long beforeId, int limit) {
        return Future.succeededFuture(List.of());
      }
      @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) {
        return Future.succeededFuture(Map.of());
      }
    };
  }

  /** 构造 Protobuf C2CReq（codecId 冻结为 0） */
  private static ImMessage pbC2CReq(long senderId, long recipientId, int msgType, String content) {
    CommonProto.MessageContent message = CommonProto.MessageContent.newBuilder()
      .setMsgTypeValue(msgType)
      .setContent(ByteString.copyFromUtf8(content))
      .setTimestamp(System.currentTimeMillis())
      .build();
    byte[] body = ChatProto.C2CReq.newBuilder()
      .setSenderId(senderId)
      .setRecipientId(recipientId)
      .setMessageId(1L)
      .setMessage(message)
      .build()
      .toByteArray();
    Map<String, String> headers = new HashMap<>();
    headers.put("userId", String.valueOf(senderId));
    return ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CommonProto.Cmd.CMD_C2C_REQ_VALUE)
      .messageId("m-1")
      .body(body)
      .varHeaders(headers)
      .build();
  }

  @Test
  @DisplayName("消息落库 seq 取收件人 id（而非发送者）")
  void doSendAssignsRecipientSeq() throws Exception {
    // 捕获 seqsvr 发号器拿到的 id
    AtomicLong capturedSeqId = new AtomicLong(-1);
    SeqClientService seqClient = new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) {
        capturedSeqId.set(id);
        return Future.succeededFuture(42L);
      }
    };
    PushRouter noopPush = new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        // no-op
      }
    };

    C2CService service = new C2CService(noopPush, stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content);

    ImMessage req = pbC2CReq(100L, 200L, 1, "hello");

    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    service.process(req).onComplete(ar -> {
      if (ar.failed()) err.set(ar.cause());
      done.countDown();
    });
    assertTrue(done.await(10, TimeUnit.SECONDS), "process 应完成");
    assertNull(err.get(), "process 失败: " + err);

    assertEquals(200L, capturedSeqId.get(),
      "消息落库的 seq 应取收件人 id（recipientId），而非发送者 id（senderId）");
  }

  @Test
  @DisplayName("媒体消息 notify 时 content 被签名")
  void imageNotifyContentIsSigned() throws Exception {
    CountDownLatch pushed = new CountDownLatch(1);
    AtomicReference<PushEnvelope> captured = new AtomicReference<>();
    PushRouter capturingPush = new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        captured.set(env);
        pushed.countDown();
      }
    };
    SeqClientService seqClient = new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) { return Future.succeededFuture(42L); }
    };
    C2CService service = new C2CService(capturingPush, stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content + "?signed");

    // key 必须是服务端签发形态且归属发送者（见 MediaKeyGuard），否则消息在落库前就被拒
    ImMessage req = pbC2CReq(100L, 200L, 2,
      "{\"key\":\"image/100/20260910/0123456789abcdef0123456789abcdef.jpg\"}");

    CountDownLatch done = new CountDownLatch(1);
    service.process(req).onComplete(ar -> done.countDown());
    assertTrue(done.await(10, TimeUnit.SECONDS));
    assertTrue(pushed.await(10, TimeUnit.SECONDS), "notify 应被推送");

    ChatProto.C2CNotify notify = ChatProto.C2CNotify.parseFrom(captured.get().getBody());
    String content = notify.getMessage().getContent().toStringUtf8();
    assertTrue(content.endsWith("?signed"), "notify content 应被签名: " + content);
  }

  @Test
  @DisplayName("notify 同时投递收件人与发送者（多端同步）并携带 clientMsgId")
  void notifyFannedToRecipientAndSender() throws Exception {
    CountDownLatch pushed = new CountDownLatch(2);
    List<PushEnvelope> captured = new CopyOnWriteArrayList<>();
    PushRouter capturingPush = new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        captured.add(env);
        pushed.countDown();
      }
    };
    SeqClientService seqClient = new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) { return Future.succeededFuture(42L); }
    };
    C2CService service = new C2CService(capturingPush, stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content);

    ImMessage req = pbC2CReq(100L, 200L, 1, "hello");

    CountDownLatch done = new CountDownLatch(1);
    service.process(req).onComplete(ar -> done.countDown());
    assertTrue(done.await(10, TimeUnit.SECONDS));
    assertTrue(pushed.await(10, TimeUnit.SECONDS), "收件人与发送者应各收到一次推送");
    assertEquals(2, captured.size());

    Set<String> targets = captured.stream().map(PushEnvelope::getTargetUserId).collect(Collectors.toSet());
    assertEquals(Set.of("200", "100"), targets, "应分别投递收件人与发送者");

    for (PushEnvelope env : captured) {
      ChatProto.C2CNotify notify = ChatProto.C2CNotify.parseFrom(env.getBody());
      assertEquals(1L, notify.getClientMsgId(), "notify 应回带 clientMsgId 供客户端合并去重");
      assertEquals(42L, notify.getSeq());
      assertNotEquals(0L, notify.getMessageId(), "notify 应携带服务端雪花消息 ID");
    }
  }

  @Test
  @DisplayName("收件人是 bot 时 notify 预下发 stream_id，普通收件人不携带")
  void notifyCarriesStreamIdOnlyForBotRecipient() throws Exception {
    SeqClientService seqClient = new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) { return Future.succeededFuture(42L); }
    };

    InMemoryStreamStateStore stateStore = new InMemoryStreamStateStore();
    StreamService streamService = new StreamService(new PushRouter(vertx), stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), stateStore,
      new StreamConfig(Set.of(200L), 64 * 1024, 256 * 1024, 600_000));

    // 用户 100 → bot 200：notify ext 应携带预下发的 stream_id（bot 依此上行分片）
    AtomicReference<ChatProto.C2CNotify> botNotify = new AtomicReference<>();
    PushRouter capturing = new PushRouter(vertx) {
      private final CountDownLatch two = new CountDownLatch(2);

      @Override
      public void push(PushEnvelope env) {
        try {
          ChatProto.C2CNotify notify = ChatProto.C2CNotify.parseFrom(env.getBody());
          botNotify.accumulateAndGet(notify, (oldOne, newOne) -> newOne);
          two.countDown();
        } catch (Exception ignored) {
        }
      }
    };
    C2CService capturingBotService = new C2CService(capturing, stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content, streamService);
    CountDownLatch done = new CountDownLatch(1);
    capturingBotService.process(pbC2CReq(100L, 200L, 1, "你好")).onComplete(ar -> done.countDown());
    assertTrue(done.await(10, TimeUnit.SECONDS));

    ChatProto.C2CNotify notify = botNotify.get();
    assertNotNull(notify, "应捕获到 notify");
    assertTrue(notify.getMessage().containsExt("stream_id"), "发往 bot 的 notify 应携带 stream_id");
    long streamId = Long.parseLong(notify.getMessage().getExtOrThrow("stream_id"));
    assertTrue(streamId > 0);

    var expectation = stateStore.get(streamId)
      .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertNotNull(expectation, "stream_id 应已在预期表登记");
    assertEquals(200L, expectation.botId());
    assertEquals(100L, expectation.recipientId());

    // 用户 100 → 普通用户 300：notify 不应携带 stream_id
    StreamService plainStreamService = new StreamService(new PushRouter(vertx), stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), new InMemoryStreamStateStore(),
      new StreamConfig(Set.of(200L), 64 * 1024, 256 * 1024, 600_000));
    AtomicReference<ChatProto.C2CNotify> plainNotify = new AtomicReference<>();
    PushRouter plainCapturing = new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        try {
          plainNotify.set(ChatProto.C2CNotify.parseFrom(env.getBody()));
        } catch (Exception ignored) {
        }
      }
    };
    C2CService plainService = new C2CService(plainCapturing, stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content, plainStreamService);
    CountDownLatch done2 = new CountDownLatch(1);
    plainService.process(pbC2CReq(100L, 300L, 1, "hi")).onComplete(ar -> done2.countDown());
    assertTrue(done2.await(10, TimeUnit.SECONDS));
    assertNotNull(plainNotify.get());
    assertFalse(plainNotify.get().getMessage().containsExt("stream_id"), "普通收件人不应携带 stream_id");
  }

  @Test
  @DisplayName("varHeader 缺失 userId 时拒绝请求，不回退信任 body.senderId")
  void rejectsMissingSenderHeader() throws Exception {
    SeqClientService seqClient = new SeqClientService(vertx) {
      @Override
      public Future<Long> fetchNextSequence(long id) { return Future.succeededFuture(42L); }
    };
    C2CService service = new C2CService(new PushRouter(vertx), stubRepo(), seqClient,
      new SnowflakeIdGenerator(1), (msgType, content) -> content);

    CommonProto.MessageContent message = CommonProto.MessageContent.newBuilder()
      .setMsgTypeValue(1)
      .setContent(ByteString.copyFromUtf8("hello"))
      .setTimestamp(System.currentTimeMillis())
      .build();
    byte[] body = ChatProto.C2CReq.newBuilder()
      .setSenderId(100L)
      .setRecipientId(200L)
      .setMessageId(1L)
      .setMessage(message)
      .build()
      .toByteArray();
    ImMessage unauthenticated = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CommonProto.Cmd.CMD_C2C_REQ_VALUE)
      .messageId("m-unauth")
      .body(body)
      .varHeaders(new HashMap<>())
      .build();

    ImMessage resp = service.process(unauthenticated).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    ChatProto.C2CResp parsed = ChatProto.C2CResp.parseFrom(resp.getBody());
    assertEquals(401, parsed.getCode(), "缺少会话身份头时应返回 401 UNAUTHORIZED");
  }
}
