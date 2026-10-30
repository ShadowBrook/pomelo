package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE;
import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_REASONING_VALUE;

/**
 * 一条流式回复的会话状态机：LLM 增量 → 合批 → CMD_STREAM_PUBLISH_REQ 上行 → finish 收尾。
 * <p>
 * 合批：LLM token 太细，按 batchIntervalMs 窗口把 pending 的思考/正文各合并成一片
 *（思考先行），seq_no 全流单调，思考/正文穿插共用一条序号（与服务端/前端约定一致）。
 * 上行经串行 Future 链保证分片按序发出；单分片失败指数退避重试（同一 seq_no 重发安全，
 * 服务端只按序号去重），finish 以 stream_id 为幂等键可安全重试。
 * 登记过期/作废（NOT_FOUND）即整条流作废：停发并回调 onTerminated。
 */
public final class StreamSession {

  private static final Logger LOG = LoggerFactory.getLogger(StreamSession.class);
  // 重试窗口必须覆盖网关重连（约 2s 起，指数退避最长 5s）：3 次/600ms 在断连窗口里
  // 会让进行中的整条流被丢弃（实测：每 15 分钟一次的网关抖动打断思考阶段的流）
  private static final int MAX_SEND_ATTEMPTS = 12;
  private static final long RETRY_BASE_DELAY_MS = 200;
  private static final long RETRY_MAX_DELAY_MS = 5_000;
  /** 思考吃光预算、没有正文时的收尾文案（落库，用户能看到而不是静默中断） */
  private static final String EMPTY_ANSWER_NOTICE =
    "（模型只输出了思考过程，没有给出结论。可以把问题拆小一些，或稍后重试。）";

  /** 上行通道抽象（GatewayClient.request 的适配点，测试可替换） */
  public interface ChunkSender {
    Future<StreamProto.StreamPublishResp> send(StreamProto.StreamChunk chunk);
  }

  private final Vertx vertx;
  private final long streamId;
  private final long botId;
  private final long recipientId;
  private final int msgType;
  private final int batchIntervalMs;
  private final ChunkSender sender;
  private final Runnable onTerminated;

  // 以下状态均在 synchronized(this) 内变更
  private final StringBuilder pendingReasoning = new StringBuilder();
  private final StringBuilder pendingAnswer = new StringBuilder();
  private final StringBuilder answerAll = new StringBuilder();
  private int seqNo;
  private boolean flushScheduled;
  private boolean dead;

  // 上行串行链：所有分片（含 finish）挂在同一条链上保证发送顺序
  private Future<Void> tail = Future.succeededFuture();

  public StreamSession(Vertx vertx, long streamId, long botId, long recipientId,
                       int msgType, int batchIntervalMs, ChunkSender sender, Runnable onTerminated) {
    this.vertx = vertx;
    this.streamId = streamId;
    this.botId = botId;
    this.recipientId = recipientId;
    this.msgType = msgType;
    this.batchIntervalMs = batchIntervalMs;
    this.sender = sender;
    this.onTerminated = onTerminated;
  }

  /** LLM 增量入口：kind 分流进 pending 缓冲，排一个合批窗口 */
  public synchronized void onDelta(int kind, String text) {
    if (dead || text.isEmpty()) {
      return;
    }
    if (kind == CONTENT_KIND_REASONING_VALUE) {
      pendingReasoning.append(text);
    } else {
      pendingAnswer.append(text);
      answerAll.append(text);
    }
    if (!flushScheduled) {
      flushScheduled = true;
      vertx.setTimer(batchIntervalMs, t -> flush());
    }
  }

  /** LLM 终态：冲掉残余 pending 后发 finish（full_text = 正文累计全文） */
  public void finish() {
    String reasoning;
    String answer;
    synchronized (this) {
      if (dead) {
        return;
      }
      flushScheduled = true;
      reasoning = pendingReasoning.toString();
      pendingReasoning.setLength(0);
      answer = pendingAnswer.toString();
      pendingAnswer.setLength(0);
    }
    if (!reasoning.isEmpty()) {
      enqueue(buildChunk(CONTENT_KIND_REASONING_VALUE, reasoning, false, ""));
    }
    if (!answer.isEmpty()) {
      enqueue(buildChunk(CONTENT_KIND_ANSWER_VALUE, answer, false, ""));
    }
    if (answerAll.length() == 0) {
      // 正文为空通常是「思考把 max_tokens 吃光了」：直接放弃会让用户只看到思考区、
      // 30s 后被前端标成「已中断」且不落库。落一条说明，让气泡正常收敛。
      if (reasoning.isEmpty() && pendingReasoning.length() == 0) {
        LOG.warn("流 {} 无任何内容（思考与正文均为空），放弃 finish", streamId);
        terminate("empty-stream");
        return;
      }
      LOG.warn("流 {} 正文为空（纯思考/被 max_tokens 截断），落说明消息", streamId);
      enqueue(buildChunk(CONTENT_KIND_ANSWER_VALUE, "", true, EMPTY_ANSWER_NOTICE));
      return;
    }
    enqueue(buildChunk(CONTENT_KIND_ANSWER_VALUE, "", true, answerAll.toString()));
  }

  /** LLM 出错：终止会话（已上行的分片保留在前端，正式消息不会落库，登记 TTL 清理） */
  public synchronized void abort(String reason) {
    LOG.warn("流 {} 异常终止: {}", streamId, reason);
    terminate("error:" + reason);
  }

  private synchronized void terminate(String cause) {
    if (dead) {
      return;
    }
    dead = true;
    LOG.info("流 {} 结束（{}），正文 {} 字", streamId, cause, answerAll.length());
    if (onTerminated != null) {
      onTerminated.run();
    }
  }

  private void flush() {
    final String reasoning;
    final String answer;
    synchronized (this) {
      if (dead) {
        return;
      }
      flushScheduled = false;
      reasoning = pendingReasoning.toString();
      pendingReasoning.setLength(0);
      answer = pendingAnswer.toString();
      pendingAnswer.setLength(0);
    }
    if (!reasoning.isEmpty()) {
      enqueue(buildChunk(CONTENT_KIND_REASONING_VALUE, reasoning, false, ""));
    }
    if (!answer.isEmpty()) {
      enqueue(buildChunk(CONTENT_KIND_ANSWER_VALUE, answer, false, ""));
    }
  }

  private void enqueue(StreamProto.StreamChunk chunk) {
    tail = tail.compose(v -> sendChunk(chunk, 1));
  }

  private Future<Void> sendChunk(StreamProto.StreamChunk chunk, int attempt) {
    if (dead) {
      return Future.succeededFuture();
    }
    return sender.send(chunk)
      .compose(resp -> {
        if (resp.getCode() == 0) {
          return Future.succeededFuture();
        }
        if (resp.getCode() == 404) {
          // 流登记不存在/过期：整条流作废，后续分片一并拒绝，不再徒劳重试
          LOG.warn("流 {} 已作废（NOT_FOUND），停止上行", streamId);
          terminate("not-found");
          return Future.succeededFuture();
        }
        return retryOrFail(chunk, attempt, "code=" + resp.getCode() + " " + resp.getMessage());
      })
      .recover(e -> retryOrFail(chunk, attempt, e.getMessage()));
  }

  private Future<Void> retryOrFail(StreamProto.StreamChunk chunk, int attempt, String reason) {
    if (attempt >= MAX_SEND_ATTEMPTS) {
      LOG.error("流 {} 分片 seqNo={} 重试耗尽: {}", streamId, chunk.getSeqNo(), reason);
      terminate("send-failed");
      return Future.succeededFuture();
    }
    long delay = Math.min(RETRY_MAX_DELAY_MS, RETRY_BASE_DELAY_MS * (1L << (attempt - 1)));
    LOG.warn("流 {} 分片 seqNo={} 第 {} 次失败（{}），{}ms 后重试",
      streamId, chunk.getSeqNo(), attempt, reason, delay);
    Future<Void> later = Future.future(p -> vertx.setTimer(delay, t -> p.complete()));
    return later.compose(v -> sendChunk(chunk, attempt + 1));
  }

  private synchronized StreamProto.StreamChunk buildChunk(int kind, String delta, boolean finish, String fullText) {
    StreamProto.StreamChunk.Builder b = StreamProto.StreamChunk.newBuilder()
      .setStreamId(streamId)
      .setSenderId(botId)
      .setRecipientId(recipientId)
      .setSeqNo(seqNo++)
      .setDelta(delta)
      .setKindValue(kind)
      .setMsgType(msgType)
      .setFinish(finish)
      .setCreatedAt(System.currentTimeMillis());
    if (finish) {
      b.setFullText(fullText);
    }
    return b.build();
  }
}
