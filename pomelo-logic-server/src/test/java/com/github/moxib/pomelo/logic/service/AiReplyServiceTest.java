package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.llm.LlmClient;
import com.github.moxib.pomelo.llm.LlmMessage;
import com.github.moxib.pomelo.llm.StreamAbortedException;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.infrastructure.AiStateStore;
import com.github.moxib.pomelo.logic.infrastructure.InMemoryStreamStateStore;
import com.github.moxib.pomelo.logic.infrastructure.MessageRepository;
import com.github.moxib.pomelo.logic.infrastructure.StreamStateStore;
import com.github.moxib.pomelo.logic.model.MessageRecord;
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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_NOTIFY_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;
import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_ANSWER;
import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_REASONING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务端 AI 代答：分片推送、收尾落库、思考不落正文、配额/并发拒绝、模型报错兜底。
 */
@DisplayName("AiReplyService 服务端代答")
class AiReplyServiceTest {

  private static final long BOT_ID = 200L;
  private static final long USER_ID = 100L;
  private static final long STREAM_ID = 355239648642994176L;

  private Vertx vertx;
  private RecordingRepo repo;
  private InMemoryStreamStateStore streamStore;
  private InMemoryAiStore aiStore;
  private List<PushEnvelope> pushed;

  /** 记录型仓储：只关心代答落的那一条 */
  private static final class RecordingRepo implements MessageRepository {
    final List<MessageRecord> saved = new CopyOnWriteArrayList<>();
    volatile boolean conflict;
    volatile boolean saveFails;

    @Override public Future<Boolean> save(MessageRecord record) { return Future.succeededFuture(true); }

    @Override
    public Future<Boolean> saveIdempotent(MessageRecord record) {
      saved.add(record);
      return saveFails ? Future.failedFuture("db down") : Future.succeededFuture(!conflict);
    }

    @Override public Future<Void> batchUpdateStatus(long recipientId, List<Long> messageIds, int newStatus) { return Future.succeededFuture(); }
    @Override public Future<List<MessageRecord>> pullPending(long recipientId, long sinceSeq, int limit) { return Future.succeededFuture(List.of()); }
    @Override public Future<MessageRecord> findById(long messageId) { return Future.succeededFuture(null); }
    @Override public Future<List<MessageRecord>> findByIds(long recipientId, List<Long> messageIds) { return Future.succeededFuture(List.of()); }
    @Override public Future<MessageRecord> findBySenderAndClientMsgId(long senderId, long clientMsgId) { return Future.succeededFuture(null); }
    @Override public Future<List<MessageRecord>> pullConversation(String conversationId, long beforeTime, long beforeId, int limit) { return Future.succeededFuture(List.of()); }
    @Override public Future<Map<Long, UserIdInfo>> findUserIdsByIds(List<Long> ids) { return Future.succeededFuture(Map.of()); }
  }

  /** 内存版 AiStateStore：可预置配额/锁状态，并记录写入的上下文 */
  private static final class InMemoryAiStore implements AiStateStore {
    boolean quotaAvailable = true;
    boolean slotAvailable = true;
    boolean historyFails;
    boolean slotReleased;
    boolean wrongTokenRelease;
    /** 当前持锁者；由测试预置成别的流即可模拟「上一条还在生成」 */
    final AtomicReference<String> owner = new AtomicReference<>();
    final List<LlmMessage> history = new ArrayList<>();
    final List<String> appended = new CopyOnWriteArrayList<>();
    final AtomicInteger quotaAttempts = new AtomicInteger();
    private final AtomicInteger tokens = new AtomicInteger();

    @Override
    public Future<List<LlmMessage>> history(long userId, int maxTurns) {
      return historyFails ? Future.failedFuture("redis 不可用") : Future.succeededFuture(List.copyOf(history));
    }

    @Override
    public Future<Void> appendHistory(long userId, String userText, String answer, int maxTurns) {
      appended.add(userText + "→" + answer);
      return Future.succeededFuture();
    }

    @Override
    public Future<Boolean> tryAcquireDailyQuota(long userId, int dailyLimit) {
      quotaAttempts.incrementAndGet();
      return Future.succeededFuture(quotaAvailable);
    }

    @Override
    public Future<String> tryAcquireStreamSlot(long userId, long ttlMs) {
      if (!slotAvailable) {
        return Future.succeededFuture(null);
      }
      String token = "slot-" + tokens.incrementAndGet();
      owner.set(token);
      return Future.succeededFuture(token);
    }

    @Override
    public Future<Void> releaseStreamSlot(long userId, String token) {
      // 与 Redis 的「值等于令牌才删」语义一致
      if (owner.compareAndSet(token, null)) {
        slotReleased = true;
      } else if (owner.get() != null) {
        wrongTokenRelease = true;
      }
      return Future.succeededFuture();
    }
  }

  /** 脚本化模型：按 kind 顺序吐增量 */
  private static final class ScriptedLlm implements LlmClient {
    final Deque<Object[]> script = new ArrayDeque<>();
    final List<List<LlmMessage>> seenHistory = new CopyOnWriteArrayList<>();

    ScriptedLlm reasoning(String t) { script.add(new Object[]{CONTENT_KIND_REASONING, t}); return this; }
    ScriptedLlm answer(String t) { script.add(new Object[]{CONTENT_KIND_ANSWER, t}); return this; }

    @Override
    public void stream(List<LlmMessage> history, String userText, Listener listener) {
      seenHistory.add(history);
      while (!script.isEmpty()) {
        Object[] next = script.poll();
        listener.onDelta((StreamProto.ContentKind) next[0], (String) next[1]);
      }
      listener.onFinished();
    }
  }

  /** 立即报错的模型 */
  private static final class FailingLlm implements LlmClient {
    @Override
    public void stream(List<LlmMessage> history, String userText, Listener listener) {
      listener.onError(new IllegalStateException("upstream 500"));
    }
  }

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
    repo = new RecordingRepo();
    streamStore = new InMemoryStreamStateStore();
    aiStore = new InMemoryAiStore();
    pushed = new CopyOnWriteArrayList<>();
  }

  @AfterEach
  void tearDown() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    vertx.close().onComplete(ar -> latch.countDown());
    latch.await(5, TimeUnit.SECONDS);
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
        return Future.succeededFuture(77L);
      }
    };
  }

  private AiReplyService service(LlmClient llm) {
    AiConfig config = new AiConfig(true, "echo", "", "", "m", "",
      1024, "2023-06-01", 6, 20, 100, 60_000L);
    return new AiReplyService(vertx, config, llm, capturingPush(), repo, seqStub(),
      streamStore, aiStore, BotPresence.fixed(false));
  }

  private List<StreamProto.StreamChunk> chunks() {
    List<StreamProto.StreamChunk> list = new ArrayList<>();
    for (PushEnvelope env : pushed) {
      assertEquals(CMD_STREAM_NOTIFY_VALUE, env.getCmd());
      assertEquals(String.valueOf(USER_ID), env.getTargetUserId());
      try {
        list.add(StreamProto.StreamChunk.parseFrom(env.getBody()));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    return list;
  }

  private static void await(java.util.function.BooleanSupplier cond) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (!cond.getAsBoolean()) {
      assertTrue(System.currentTimeMillis() < deadline, "等待条件超时");
      Thread.sleep(10);
    }
  }

  @Test
  @DisplayName("正常代答：思考与正文分片都推送，收尾只落正文且 msg_type=MARKDOWN")
  void streamsAndPersistsAnswerOnly() throws Exception {
    ScriptedLlm llm = new ScriptedLlm().reasoning("先想").answer("答案").answer("续写");
    service(llm).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !repo.saved.isEmpty());

    List<StreamProto.StreamChunk> sent = chunks();
    assertTrue(sent.stream().anyMatch(c -> c.getKind() == CONTENT_KIND_REASONING && c.getDelta().contains("先想")));
    assertTrue(sent.stream().anyMatch(c -> c.getKind() == CONTENT_KIND_ANSWER && c.getDelta().contains("答案")));
    // seq_no 全流单调
    for (int i = 1; i < sent.size(); i++) {
      assertTrue(sent.get(i).getSeqNo() > sent.get(i - 1).getSeqNo());
    }
    assertEquals(1, repo.saved.size());
    MessageRecord record = repo.saved.get(0);
    assertEquals(STREAM_ID, record.getId(), "messageId 复用预下发的 stream_id");
    assertEquals(STREAM_ID, record.getClientMsgId(), "幂等键 = stream_id");
    assertEquals("答案续写", record.getContent(), "落库正文不含思考");
    assertEquals(MSG_TYPE_MARKDOWN_VALUE, record.getMsgType());
    assertEquals(77L, record.getSeq());
    // 上下文按「问→答」入档，且放锁
    assertEquals(List.of("你好→答案续写"), aiStore.appended);
    assertTrue(aiStore.slotReleased);
    assertFalse(aiStore.wrongTokenRelease, "收尾必须用自己抢锁时的令牌释放");
  }

  @Test
  @DisplayName("配额用尽：只推一条提示，不落库、不占用正式消息")
  void quotaExhaustedSendsNoticeOnly() throws Exception {
    aiStore.quotaAvailable = false;
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !pushed.isEmpty());

    List<StreamProto.StreamChunk> sent = chunks();
    assertEquals(1, sent.size());
    assertEquals(CONTENT_KIND_ANSWER, sent.get(0).getKind());
    assertTrue(sent.get(0).getDelta().contains("今日 AI 使用次数已用完"));
    assertTrue(repo.saved.isEmpty());
  }

  @Test
  @DisplayName("同一用户已有流在生成：推繁忙提示，不重复生成")
  void busyUserGetsNotice() throws Exception {
    aiStore.slotAvailable = false;
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !pushed.isEmpty());

    assertTrue(chunks().get(0).getDelta().contains("上一条还在生成中"));
    assertTrue(repo.saved.isEmpty());
  }

  @Test
  @DisplayName("已有流在生成时：不碰对方持有的单流锁，否则两条流会并行互相打乱")
  void busyUserKeepsExistingLock() throws Exception {
    aiStore.slotAvailable = false;
    aiStore.owner.set("另一条流的令牌");
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !pushed.isEmpty());

    assertEquals("另一条流的令牌", aiStore.owner.get(), "没抢到锁的一方不能删除持有者的锁");
    assertTrue(repo.saved.isEmpty());
  }

  @Test
  @DisplayName("抢到锁后链路失败（读上下文报错）：释放自己的锁并记录 error")
  void failureAfterAcquiringLockReleasesOwnLock() throws Exception {
    aiStore.historyFails = true;
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> aiStore.slotReleased);

    assertNull(aiStore.owner.get());
    assertTrue(pushed.isEmpty(), "上下文都读不到时不应推送任何分片");
  }

  @Test
  @DisplayName("模型报错且没有正文：落兜底文案，用户不会只看到空气泡")
  void modelErrorFallsBackToNoticeMessage() throws Exception {
    service(new FailingLlm()).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !repo.saved.isEmpty());

    MessageRecord record = repo.saved.get(0);
    assertTrue(record.getContent().contains("AI 暂时不可用"));
    assertEquals(MSG_TYPE_MARKDOWN_VALUE, record.getMsgType());
  }

  @Test
  @DisplayName("流被截断：不落半截回答、不写记忆，释放锁并推中断提示")
  void truncatedStreamIsNotPersisted() throws Exception {
    LlmClient aborted = new LlmClient() {
      @Override
      public void stream(List<LlmMessage> history, String userText, Listener listener) {
        listener.onDelta(CONTENT_KIND_ANSWER, "半截");
        listener.onError(new StreamAbortedException("模型流在结束标记前中断"));
      }
    };
    service(aborted).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> aiStore.slotReleased);

    assertTrue(repo.saved.isEmpty(), "截断内容不能作为正式消息落库");
    assertTrue(aiStore.appended.isEmpty(), "截断内容不能写入对话记忆");
    assertTrue(chunks().stream().anyMatch(c -> c.getDelta().contains("回复已中断")));
  }

  @Test
  @DisplayName("落库失败：仍释放单流锁，不写对话记忆")
  void persistFailureReleasesLock() throws Exception {
    repo.saveFails = true;
    service(new ScriptedLlm().answer("答案")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> aiStore.slotReleased);

    assertTrue(aiStore.appended.isEmpty(), "落库失败不应入档");
    assertFalse(aiStore.wrongTokenRelease, "释放必须使用自己的令牌");
  }

  @Test
  @DisplayName("思考吃光预算、正文为空：落说明消息而不是静默中断")
  void emptyAnswerPersistsNotice() throws Exception {
    ScriptedLlm llm = new ScriptedLlm().reasoning("想了很多但没结论");
    service(llm).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> !repo.saved.isEmpty());

    MessageRecord record = repo.saved.get(0);
    assertTrue(record.getContent().contains("只输出了思考过程"));
    assertEquals(MSG_TYPE_MARKDOWN_VALUE, record.getMsgType());
  }

  @Test
  @DisplayName("在线判定：bot 在线时服务端不接管")
  void doesNotAnswerWhenBotOnline() throws Exception {
    AiConfig config = new AiConfig(true, "echo", "", "", "m", "",
      1024, "2023-06-01", 6, 20, 100, 60_000L);
    AiReplyService svc = new AiReplyService(vertx, config, new ScriptedLlm(), capturingPush(),
      repo, seqStub(), streamStore, aiStore, BotPresence.fixed(true));

    Boolean should = svc.shouldAnswer(BOT_ID).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertFalse(should, "在线时应由 bot 自行回复");
  }

  @Test
  @DisplayName("未启用代答（serverFallback=false）时不接管")
  void disabledConfigNeverAnswers() throws Exception {
    AiConfig config = new AiConfig(false, "echo", "", "", "m", "",
      1024, "2023-06-01", 6, 20, 100, 60_000L);
    AiReplyService svc = new AiReplyService(vertx, config, new ScriptedLlm(), capturingPush(),
      repo, seqStub(), streamStore, aiStore, BotPresence.fixed(false));

    assertFalse(svc.shouldAnswer(BOT_ID).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("落库命中幂等：仍清理登记并放锁（bot 与代答撞车的收敛路径）")
  void idempotentConflictStillCleansUp() throws Exception {
    repo.conflict = true;
    service(new ScriptedLlm().answer("答案")).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    await(() -> aiStore.slotReleased);

    assertEquals(1, repo.saved.size(), "落库尝试一次");
    assertTrue(aiStore.slotReleased, "锁必须释放，否则该用户后续无法再对话");
    // 冲突说明另一方已落库同一条消息；上下文仍按本次问答入档，避免用户上下文断档
    assertEquals(List.of("你好→答案"), aiStore.appended);
  }

  @Test
  @DisplayName("抢单流锁失败时不白扣用户当日配额；配额用尽时立即释放已抢到的单流锁")
  void slotFailureDoesNotConsumeQuotaAndQuotaExhaustionReleasesSlot() throws Exception {
    aiStore.slotAvailable = false;
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID, "忙线请求");
    await(() -> !pushed.isEmpty());
    assertEquals(0, aiStore.quotaAttempts.get(), "上一条仍在生成时不得白扣用户日配额");

    pushed.clear();
    aiStore.slotAvailable = true;
    aiStore.quotaAvailable = false;
    service(new ScriptedLlm().answer("不该出现")).answer(BOT_ID, USER_ID, STREAM_ID + 1, "超额请求");
    await(() -> !pushed.isEmpty());
    assertTrue(aiStore.slotReleased, "配额用尽分支必须释放已占用的单流锁");
    assertNull(aiStore.owner.get());
  }

  @Test
  @DisplayName("流已被在线 bot 抢先认领时服务端跳过代答；模型报错兜底文案不写入对话记忆")
  void skipsWhenClaimedByBotAndDoesNotRecordFallbackInHistory() throws Exception {
    streamStore.register(STREAM_ID, BOT_ID, USER_ID, 60_000L);
    streamStore.tryClaim(STREAM_ID, StreamStateStore.OWNER_BOT);

    AtomicInteger llmCalls = new AtomicInteger();
    LlmClient spyLlm = (history, userText, listener) -> {
      llmCalls.incrementAndGet();
      listener.onDelta(CONTENT_KIND_ANSWER, "不该调用");
      listener.onFinished();
    };
    service(spyLlm).answer(BOT_ID, USER_ID, STREAM_ID, "你好");
    Thread.sleep(60);
    assertEquals(0, llmCalls.get(), "bot 已认领同一条流时服务端不得再启动生成");
    assertEquals(0, aiStore.quotaAttempts.get(), "未接管时不得扣配额");

    // 模型异常回退文案落库后不得污染后续多轮上下文
    service(new FailingLlm()).answer(BOT_ID, USER_ID, STREAM_ID + 9, "再试");
    await(() -> !repo.saved.isEmpty());
    assertTrue(aiStore.appended.isEmpty(), "出错兜底文案不得写入对话历史");
  }
}
