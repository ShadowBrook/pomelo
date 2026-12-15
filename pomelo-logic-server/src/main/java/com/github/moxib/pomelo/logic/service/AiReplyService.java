package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.logic.infrastructure.AiStateStore;
import com.github.moxib.pomelo.logic.infrastructure.MessageRepository;
import com.github.moxib.pomelo.logic.infrastructure.StreamStateStore;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.llm.LlmClient;
import com.github.moxib.pomelo.llm.LlmMessage;
import com.github.moxib.pomelo.llm.StreamAbortedException;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.model.PushEnvelope;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_NOTIFY_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;

/**
 * 服务端 AI 代答（bot 进程离线时的兜底）。
 * <p>
 * 触发条件由调用方（C2CService）判定：收件人是 AI 账号且**没有在线路由**。
 * 代答复用消息投递时预分配的 {@code stream_id}：分片直接经 PushRouter 推给用户
 * （不发 StreamPublishReq、不需要预期流登记），收尾以同一 id 落一条正式消息，
 * 并清理登记——bot 之后若恢复并尝试上行同一流，会因登记消失拿到 NOT_FOUND 而停手，
 * 天然幂等、不会双份回复。
 * <p>
 * 思考分片（kind=REASONING）与 bot 模式一致：瞬态推送、不落库；<b>落库正文只含
 * 思考之后的答案增量</b>（{@code full_text} 语义与 bot 上行一致）。
 * <p>
 * 资源约束：服务端 key 计费，因此按用户做日配额（{@code ai.dailyQuota}）与
 * 单流占位（{@code ai.inflightTtlMs}）；超限/占用中都会以一条普通回复告知用户。
 */
public class AiReplyService {

  private static final Logger LOG = LoggerFactory.getLogger(AiReplyService.class);

  /** 回复正文的消息类型：模型输出为 markdown（与 bot 模式一致） */
  private static final int REPLY_MSG_TYPE = MSG_TYPE_MARKDOWN_VALUE;
  /** 中断兜底文案：模型报错且已出内容为空时落这条，避免用户只看到一个空气泡 */
  private static final String FALLBACK_TEXT = "（AI 暂时不可用，请稍后重试）";
  /** 思考吃光预算、没有正文时的收尾文案（与 bot 侧一致） */
  private static final String EMPTY_ANSWER_NOTICE =
    "（模型只输出了思考过程，没有给出结论。可以把问题拆小一些，或稍后重试。）";

  private final Vertx vertx;
  private volatile AiConfig config;
  private volatile LlmClient llm;
  private final PushRouter pushRouter;
  private final MessageRepository messageRepo;
  private final SeqClientService seqClient;
  private final StreamStateStore streamStateStore;
  private final AiStateStore aiStateStore;
  private final BotPresence presence;

  public AiReplyService(Vertx vertx, AiConfig config, LlmClient llm, PushRouter pushRouter,
                        MessageRepository messageRepo, SeqClientService seqClient,
                        StreamStateStore streamStateStore, AiStateStore aiStateStore,
                        BotPresence presence) {
    this.vertx = vertx;
    this.config = config;
    this.llm = llm;
    this.pushRouter = pushRouter;
    this.messageRepo = messageRepo;
    this.seqClient = seqClient;
    this.streamStateStore = streamStateStore;
    this.aiStateStore = aiStateStore;
    this.presence = presence;
  }

  public boolean enabled() {
    return config.usable() && llm != null;
  }

  /** 热更新服务端 AI 代答配置与底层 LLM 客户端 */
  public void reload(AiConfig nextConfig, LlmClient nextLlm) {
    if (nextConfig != null) {
      this.config = nextConfig;
    }
    this.llm = nextLlm;
  }

  /**
   * 是否需要服务端接管这条流：AI 账号当前没有在线会话。
   * 在线时由 bot 进程处理（它自己会收 C2C_NOTIFY 并上行分片），服务端不得重复回答。
   */
  public Future<Boolean> shouldAnswer(long botId) {
    if (!enabled()) {
      return Future.succeededFuture(false);
    }
    return presence.isOnline(botId)
      .map(online -> !online)
      .otherwise(false);
  }

  /**
   * 生成一条流式回复（异步，不阻塞调用方）。
   *
   * @param botId    AI 账号（作为消息发送者）
   * @param userId   提问用户
   * @param streamId 预分配的流 id（同时是收尾正式消息的 messageId）
   * @param userText 用户消息正文
   */
  public void answer(long botId, long userId, long streamId, String userText) {
    // 1) 原子认领流归属：若在线 bot 已抢先上行认领则立即放弃，消除上下线抖动窗口的双路回复
    streamStateStore.tryClaim(streamId, StreamStateStore.OWNER_SERVER)
      .otherwise(StreamStateStore.ClaimResult.NOT_FOUND)
      .compose(claim -> {
        if (claim == StreamStateStore.ClaimResult.CONFLICT) {
          LOG.info("流已由在线 bot 认领，跳过服务端代答: userId={} streamId={}", userId, streamId);
          metric("bot_claimed");
          return Future.succeededFuture();
        }
        // 2) 先抢单流锁再扣日配额：避免"上一条还在生成中"的并发请求白扣用户当日配额
        return aiStateStore.tryAcquireStreamSlot(userId, config.inflightTtlMs())
          .compose(token -> {
            // 没抢到锁：锁属于正在生成的那条流，这里只告知、不释放且不扣配额
            if (token == null) {
              LOG.info("该用户已有生成中的回复，跳过: userId={} streamId={}", userId, streamId);
              metric("busy");
              return notice(botId, userId, streamId, "上一条还在生成中，请稍候再试。");
            }
            return aiStateStore.tryAcquireDailyQuota(userId, config.dailyQuota())
              .compose(ok -> {
                if (!ok) {
                  LOG.info("AI 日配额已用尽: userId={} limit={}", userId, config.dailyQuota());
                  metric("quota");
                  return aiStateStore.releaseStreamSlot(userId, token)
                    .otherwise(v -> null)
                    .compose(v -> notice(botId, userId, streamId,
                      "今日 AI 使用次数已用完（" + config.dailyQuota() + " 次/天），明天再来吧。"));
                }
                return generate(botId, userId, streamId, userText, token);
              })
              .onFailure(e -> aiStateStore.releaseStreamSlot(userId, token));
          });
      })
      .onFailure(e -> {
        LOG.error("服务端代答失败: userId={} streamId={}", userId, streamId, e);
        metric("error");
      });
  }

  private Future<Void> generate(long botId, long userId, long streamId, String userText, String slotToken) {
    return aiStateStore.history(userId, config.historyTurns())
      .compose(history -> startStream(botId, userId, streamId, userText, slotToken, history));
  }

  private Future<Void> startStream(long botId, long userId, long streamId, String userText,
                                   String slotToken, List<LlmMessage> history) {
    StringBuilder pendingReasoning = new StringBuilder();
    StringBuilder pendingAnswer = new StringBuilder();
    StringBuilder answerAll = new StringBuilder();
    int[] seqNo = {0};
    long[] pendingFlush = {-1};

    Runnable flush = () -> {
      String reasoning;
      String answer;
      synchronized (pendingReasoning) {
        pendingFlush[0] = -1;
        reasoning = pendingReasoning.toString();
        pendingReasoning.setLength(0);
        answer = pendingAnswer.toString();
        pendingAnswer.setLength(0);
        if (!reasoning.isEmpty()) {
          pushChunk(botId, userId, streamId, seqNo[0]++,
            StreamProto.ContentKind.CONTENT_KIND_REASONING_VALUE, reasoning);
        }
        if (!answer.isEmpty()) {
          pushChunk(botId, userId, streamId, seqNo[0]++,
            StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE, answer);
        }
      }
    };

    Promise<Void> promise = Promise.promise();
    llm.stream(history, userText, new LlmClient.Listener() {
      @Override
      public void onDelta(StreamProto.ContentKind kind, String text) {
        synchronized (pendingReasoning) {
          if (kind == StreamProto.ContentKind.CONTENT_KIND_REASONING) {
            pendingReasoning.append(text);
          } else {
            pendingAnswer.append(text);
            answerAll.append(text);
          }
          if (pendingFlush[0] == -1) {
            pendingFlush[0] = vertx.setTimer(config.batchIntervalMs(), t -> flush.run());
          }
        }
      }

      @Override
      public void onFinished() {
        flush.run();
        finish(botId, userId, streamId, slotToken, userText, answerAll.toString(), "ok")
          .onComplete(ar -> {
            if (ar.failed()) {
              promise.fail(ar.cause());
            } else {
              promise.complete();
            }
          });
      }

      @Override
      public void onError(Throwable t) {
        flush.run();
        if (t instanceof StreamAbortedException) {
          // 超时/连接提前关闭/供应商明确截断：半截回答不能落库占正式消息
          LOG.warn("服务端代答中断，不落库: streamId={} {}", streamId, t.getMessage());
          pushChunk(botId, userId, streamId, seqNo[0]++,
            StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE, "（回复已中断，请重试）");
          streamStateStore.clear(streamId).otherwise(v -> null)
            .compose(v -> aiStateStore.releaseStreamSlot(userId, slotToken))
            .onComplete(ar -> {
              metric("aborted");
              promise.complete();
            });
          return;
        }
        LOG.warn("服务端代答模型报错: streamId={} {}", streamId, t.getMessage());
        String text = answerAll.isEmpty() ? FALLBACK_TEXT : answerAll.toString();
        finish(botId, userId, streamId, slotToken, userText, text, "model_error")
          .onComplete(ar -> {
            if (ar.failed()) {
              promise.fail(ar.cause());
            } else {
              promise.complete();
            }
          });
      }
    });
    return promise.future();
  }

  /**
   * 配额/并发的告知：不落库、只推一片正文——用户看得到原因，但不占用正式消息。
   * （与"限量提示算 AI 回复"区分：这类提示不该进入历史与上下文。）
   */
  private Future<Void> notice(long botId, long userId, long streamId, String notice) {
    pushChunk(botId, userId, streamId, 0,
      StreamProto.ContentKind.CONTENT_KIND_ANSWER_VALUE, notice);
    // 清理登记：这条流不会再落库，避免 10 分钟后无谓过期
    return streamStateStore.clear(streamId).otherwise(v -> null).mapEmpty();
  }

  /** 收尾：取 seq → 幂等落库（id/clientMsgId = stream_id）→ 清登记 → 记上下文 → 放锁 */
  private Future<Void> finish(long botId, long userId, long streamId, String slotToken, String userText,
                              String fullText, String outcome) {
    String text = fullText;
    boolean recordMemory = "ok".equals(outcome);
    if (text == null || text.isEmpty()) {
      // 思考把 max_tokens 吃光：落一条说明，避免用户只看到思考区然后被标「已中断」
      LOG.warn("服务端代答正文为空（纯思考/被截断），落说明: streamId={}", streamId);
      text = EMPTY_ANSWER_NOTICE;
      recordMemory = false;
    }
    final String persistText = text;
    final boolean shouldRecordMemory = recordMemory;
    long now = System.currentTimeMillis();
    return seqClient.fetchNextSequence(userId)
      .compose(seq -> messageRepo.saveIdempotent(MessageRecord.builder()
        .id(streamId)
        .senderId(botId)
        .recipientId(userId)
        .conversationId(MessageRecord.buildConversationId(botId, userId))
        .msgType(REPLY_MSG_TYPE)
        .content(persistText)
        .seq(seq)
        .status(0)
        .createdAt(now)
        .clientMsgId(streamId)
        .build()))
      .compose(inserted -> streamStateStore.clear(streamId).otherwise(v -> null)
        .compose(v -> shouldRecordMemory
          ? aiStateStore.appendHistory(userId, userText, persistText, config.historyTurns())
          : Future.succeededFuture())
        .otherwise(v -> null))
      .onComplete(ar -> {
        // 落库失败也必须释放单流锁，否则该用户要等 TTL 才能再次提问
        aiStateStore.releaseStreamSlot(userId, slotToken);
        metric(ar.succeeded() ? outcome : "persist_error");
      })
      .mapEmpty();
  }

  private void pushChunk(long botId, long userId, long streamId, int seqNo, int kind, String delta) {
    byte[] body = StreamProto.StreamChunk.newBuilder()
      .setStreamId(streamId)
      .setSenderId(botId)
      .setRecipientId(userId)
      .setSeqNo(seqNo)
      .setDelta(delta)
      .setKindValue(kind)
      .setMsgType(REPLY_MSG_TYPE)
      .setCreatedAt(System.currentTimeMillis())
      .build()
      .toByteArray();
    pushRouter.push(new PushEnvelope(String.valueOf(userId), CMD_STREAM_NOTIFY_VALUE, body));
  }

  private void metric(String result) {
    PomeloMetrics.counter("im.ai.reply.total", "mode", "server", "result", result).increment();
  }

}
