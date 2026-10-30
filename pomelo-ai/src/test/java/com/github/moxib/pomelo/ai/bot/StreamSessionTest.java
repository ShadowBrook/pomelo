package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE;
import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_REASONING_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StreamSession 状态机回归：合批、seq_no 全流单调（思考/正文穿插）、
 * finish 携带正文全文、空正文放弃 finish、NOT_FOUND 作废、失败重试。
 */
@DisplayName("StreamSession 流式会话状态机")
class StreamSessionTest {

  private static final long STREAM_ID = 355239648642994176L;
  private static final long BOT_ID = 200L;
  private static final long USER_ID = 100L;

  private Vertx vertx;

  /** 记录型 sender：可编程每次响应（默认 code=0），记录全部上行分片 */
  private static final class RecordingSender implements StreamSession.ChunkSender {
    final List<StreamProto.StreamChunk> sent = new CopyOnWriteArrayList<>();
    final Queue<Future<StreamProto.StreamPublishResp>> script = new ConcurrentLinkedQueue<>();

    @Override
    public Future<StreamProto.StreamPublishResp> send(StreamProto.StreamChunk chunk) {
      sent.add(chunk);
      Future<StreamProto.StreamPublishResp> next = script.poll();
      if (next != null) {
        return next;
      }
      return Future.succeededFuture(resp(0));
    }

    private static StreamProto.StreamPublishResp resp(int code) {
      return StreamProto.StreamPublishResp.newBuilder().setCode(code).build();
    }

    Future<StreamProto.StreamPublishResp> fail() {
      return Future.failedFuture(new IllegalStateException("网络抖动"));
    }

    Future<StreamProto.StreamPublishResp> code(int code) {
      return Future.succeededFuture(resp(code));
    }
  }

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
  }

  @AfterEach
  void tearDown() {
    CountDownLatch latch = new CountDownLatch(1);
    vertx.close().onComplete(ar -> latch.countDown());
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void await(BooleanSupplier cond) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 10_000;
    while (!cond.getAsBoolean()) {
      assertTrue(System.currentTimeMillis() < deadline, "等待条件超时");
      Thread.sleep(20);
    }
  }

  private StreamSession newSession(RecordingSender sender, Runnable onTerminated) {
    return new StreamSession(vertx, STREAM_ID, BOT_ID, USER_ID,
      10, 40, sender, onTerminated);
  }

  @Test
  @DisplayName("合批：同窗口内的多个 delta 合并成一片，思考/正文各一片且思考先行")
  void batchesDeltasPerKind() throws Exception {
    RecordingSender sender = new RecordingSender();
    StreamSession session = newSession(sender, null);

    session.onDelta(CONTENT_KIND_REASONING_VALUE, "思");
    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "答");
    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "案");
    session.finish();

    await(() -> sender.sent.size() >= 3);
    await(() -> sender.sent.stream().anyMatch(StreamProto.StreamChunk::getFinish));

    // 思考一片、正文一片（合批）、finish 一片；正文不含思考内容
    assertEquals(3, sender.sent.size(), "思考/正文/finish 各一片");
    assertEquals(CONTENT_KIND_REASONING_VALUE, sender.sent.get(0).getKindValue());
    assertEquals("思", sender.sent.get(0).getDelta());
    assertEquals(CONTENT_KIND_ANSWER_VALUE, sender.sent.get(1).getKindValue());
    assertEquals("答案", sender.sent.get(1).getDelta());
    StreamProto.StreamChunk finish = sender.sent.get(2);
    assertTrue(finish.getFinish());
    assertEquals("答案", finish.getFullText(), "full_text 是正文累计全文");
  }

  @Test
  @DisplayName("seq_no 全流单调：思考与正文穿插共用一条序列，msg_type 随片携带")
  void seqNoMonotonicAcrossKinds() throws Exception {
    RecordingSender sender = new RecordingSender();
    StreamSession session = newSession(sender, null);

    session.onDelta(CONTENT_KIND_REASONING_VALUE, "r1");
    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "a1");
    session.finish();

    await(() -> sender.sent.size() >= 3
      && sender.sent.stream().anyMatch(StreamProto.StreamChunk::getFinish));
    // 序号按发送顺序 0,1,2……每个分片递增
    for (int i = 0; i < sender.sent.size(); i++) {
      assertEquals(i, sender.sent.get(i).getSeqNo());
      assertEquals(10, sender.sent.get(i).getMsgType());
      assertEquals(STREAM_ID, sender.sent.get(i).getStreamId());
      assertEquals(BOT_ID, sender.sent.get(i).getSenderId());
      assertEquals(USER_ID, sender.sent.get(i).getRecipientId());
    }
  }

  @Test
  @DisplayName("只有思考没有正文：照常发 finish，落一条说明（思考吃光 max_tokens 的场景）")
  void reasoningOnlyFinishesWithNotice() throws Exception {
    RecordingSender sender = new RecordingSender();
    StreamSession session = newSession(sender, null);

    session.onDelta(CONTENT_KIND_REASONING_VALUE, "只有思考");
    session.finish();

    await(() -> sender.sent.stream().anyMatch(StreamProto.StreamChunk::getFinish));
    StreamProto.StreamChunk finish = sender.sent.stream()
      .filter(StreamProto.StreamChunk::getFinish).findFirst().orElseThrow();
    assertTrue(finish.getFullText().contains("只输出了思考过程"),
      "应落说明文案而不是静默放弃：实际=" + finish.getFullText());
  }

  @Test
  @DisplayName("思考与正文都为空：放弃 finish（没有可落库内容）")
  void emptyStreamSkipsFinish() throws Exception {
    RecordingSender sender = new RecordingSender();
    AtomicBoolean terminated = new AtomicBoolean(false);
    StreamSession session = newSession(sender, () -> terminated.set(true));

    session.finish();

    await(terminated::get);
    assertTrue(sender.sent.stream().noneMatch(StreamProto.StreamChunk::getFinish));
  }

  @Test
  @DisplayName("NOT_FOUND 即作废：后续 delta 不再上行，回调 onTerminated")
  void notFoundInvalidatesStream() throws Exception {
    RecordingSender sender = new RecordingSender();
    sender.script.add(sender.code(404));
    AtomicBoolean terminated = new AtomicBoolean(false);
    StreamSession session = newSession(sender, () -> terminated.set(true));

    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "x");
    await(terminated::get);

    int afterDead = sender.sent.size();
    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "y");
    session.finish();
    await(() -> true);
    assertEquals(afterDead, sender.sent.size(), "作废后不再上行任何分片");
  }

  @Test
  @DisplayName("单分片失败指数退避重试：同一 seq_no 重发直到成功")
  void retriesFailedChunkWithSameSeqNo() throws Exception {
    RecordingSender sender = new RecordingSender();
    sender.script.add(sender.fail());
    sender.script.add(sender.code(500));
    StreamSession session = newSession(sender, null);

    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "重试");
    session.finish();

    // 三次尝试（失败/500/成功）+ finish = 4 片
    await(() -> sender.sent.size() >= 4
      && sender.sent.stream().anyMatch(StreamProto.StreamChunk::getFinish));
    assertEquals(0, sender.sent.get(0).getSeqNo());
    assertEquals(0, sender.sent.get(1).getSeqNo(), "重发共用同一分片（同一 seq_no）");
    assertEquals(0, sender.sent.get(2).getSeqNo());
    assertEquals("重试", sender.sent.get(2).getDelta());
    assertEquals(1, sender.sent.get(3).getSeqNo(), "seq_no 在分片被受理后才推进");
    assertTrue(sender.sent.get(3).getFinish());
  }

  @Test
  @DisplayName("onDelta 在终止后被忽略（迟到分片/重复终态安全）")
  void ignoresDeltasAfterTermination() throws Exception {
    RecordingSender sender = new RecordingSender();
    sender.script.add(sender.code(404));
    StreamSession session = newSession(sender, null);

    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "a");
    await(() -> !sender.sent.isEmpty());
    session.onDelta(CONTENT_KIND_ANSWER_VALUE, "b");
    session.finish();
    await(() -> true);
    assertEquals(1, sender.sent.size());
  }
}
