package com.github.moxib.pomelo.logic.ai;

import com.github.moxib.pomelo.logic.chat.C2CService;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.chat.MessageRepository;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.StreamExpectation;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_NOTIFY_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_PUBLISH_RESP_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_TEXT_VALUE;

/**
 * LLM 流式回复服务（docs/2026-09-03-llm-stream-message-design.md 方案 A）。
 * <p>
 * 分片是瞬态推送：不落库、不占收件人 seq、不做全量 ACK，逐片经 PushRouter
 * 精确转推在线目标用户（离线直接丢弃，由收尾正式消息 + 离线 PULL 补齐）。
 * finish 分片触发收尾：以预下发的 stream_id 为 messageId 取 seq 落一条完整
 * 正式 C2C 消息，不再补推 C2C_NOTIFY（避免与已打出的分片内容重复）。
 * <p>
 * bot 合法性双重校验：上行账号必须在 {@code stream.botUserIds} 白名单，且
 * stream_id 必须是 C2CService 投递消息给该 bot 时在 StreamStateStore 登记
 * 过的预期流（绑定 bot 与目标用户，TTL 内有效；finish 落库后清理，过期未
 * finish 即整条流作废不落库）。
 */
public class StreamService {

  private static final Logger LOG = LoggerFactory.getLogger(StreamService.class);

  // 收尾落库允许的正文消息类型：流式正文只可能是这两种，白名单外的值按 TEXT 兜底
  //（bot 是第一方白名单账号，此处防的是 bug 而非恶意——比如误传 IMAGE 导致读侧按媒体解析）
  private static final Set<Integer> ALLOWED_MSG_TYPES = Set.of(MSG_TYPE_TEXT_VALUE, MSG_TYPE_MARKDOWN_VALUE);

  private final PushRouter pushRouter;
  private final MessageRepository messageRepo;
  private final SeqClientService seqClient;
  private final SnowflakeIdGenerator snowflake;
  private final StreamStateStore stateStore;
  private volatile StreamConfig config;

  public StreamService(PushRouter pushRouter, MessageRepository messageRepo,
                       SeqClientService seqClient, SnowflakeIdGenerator snowflake,
                       StreamStateStore stateStore, StreamConfig config) {
    this.pushRouter = pushRouter;
    this.messageRepo = messageRepo;
    this.seqClient = seqClient;
    this.snowflake = snowflake;
    this.stateStore = stateStore;
    this.config = config;
  }

  public void reload(StreamConfig nextConfig) {
    if (nextConfig != null) {
      this.config = nextConfig;
    }
  }

  /**
   * C2C 投递目标为 bot 时预登记一条流：分配 stream_id（即收尾正式消息的
   * messageId），经 C2CNotify ext 下发给 bot。未启用通道或目标非 bot 返回 0，
   * 调用方按普通消息处理；登记失败降级为普通消息（放弃本次流式能力）。
   */
  public Future<Long> prepareStream(long userId, long botId) {
    if (!config.enabled() || !config.isBot(botId)) {
      return Future.succeededFuture(0L);
    }
    long streamId = snowflake.nextId();
    return stateStore.register(streamId, botId, userId, config.expectTtlMs())
      .map(v -> streamId)
      .otherwise(e -> {
        LOG.warn("流登记失败，本次投递降级为普通消息: botId={} userId={}", botId, userId, e);
        return 0L;
      });
  }

  public Future<ImMessage> process(ImMessage message) {
    long startNanos = System.nanoTime();
    AtomicReference<String> type = new AtomicReference<>("unknown");
    return processInternal(message, type)
      .onComplete(ar -> {
        PomeloMetrics.histogramTimer("im.stream.publish.latency", "type", type.get())
          .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        PomeloMetrics.counter("im.stream.publish.total", "type", type.get(),
          "result", ar.succeeded() ? "ok" : "fail").increment();
      });
  }

  private Future<ImMessage> processInternal(ImMessage message, AtomicReference<String> type) {
    try {
      StreamProto.StreamChunk req = WireResponder.parseBody(message, StreamProto.StreamPublishReq.parser()).getChunk();
      long botId = resolveBotId(message);
      type.set(req.getFinish() ? "finish" : "delta");

      if (botId == 0) {
        return Future.succeededFuture(
          WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.UNAUTHORIZED, "缺少会话身份"));
      }
      if (!config.isBot(botId)) {
        return Future.succeededFuture(
          WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.UNAUTHORIZED, "仅 bot 账号可发布流式分片"));
      }
      if (req.getStreamId() <= 0 || req.getRecipientId() <= 0) {
        return Future.succeededFuture(
          WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "streamId 和 recipientId 必须为正"));
      }
      if (req.getFinish()) {
        if (utf8Len(req.getFullText()) == 0) {
          // 纯思考流（reasoning 中 length 用尽/出错）没有正文可落：拒绝收尾，
          // 登记留给 TTL 清理；客户端气泡保留已出思考并按超时标注中断
          return Future.succeededFuture(
            WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "full_text 为空，拒绝落空消息"));
        }
        if (utf8Len(req.getFullText()) > config.maxStreamBytes()) {
          return Future.succeededFuture(
            WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "full_text 超过流内容上限"));
        }
      } else if (utf8Len(req.getDelta()) > config.maxChunkBytes()) {
        return Future.succeededFuture(
          WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "单分片超过大小上限"));
      }

      return stateStore.get(req.getStreamId())
        .compose(expectation -> {
          if (expectation == null) {
            return Future.succeededFuture(
              WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.NOT_FOUND, "流不存在或已过期"));
          }
          if (expectation.botId() != botId) {
            return Future.succeededFuture(
              WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.UNAUTHORIZED, "流归属与上行账号不符"));
          }
          if (expectation.recipientId() != req.getRecipientId()) {
            return Future.succeededFuture(
              WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "目标用户与流登记不符"));
          }
          return stateStore.tryClaim(req.getStreamId(), StreamStateStore.OWNER_BOT)
            .compose(claim -> {
              if (claim == StreamStateStore.ClaimResult.NOT_FOUND) {
                return Future.succeededFuture(
                  WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.NOT_FOUND, "流不存在或已过期"));
              }
              if (claim == StreamStateStore.ClaimResult.CONFLICT) {
                // 返回 NOT_FOUND 使 bot StreamSession 立即终止本条流而不再重试
                LOG.info("流已由服务端代答接管，拒绝 bot 重复上行: streamId={} botId={}", req.getStreamId(), botId);
                return Future.succeededFuture(
                  WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.NOT_FOUND, "流已由服务端代答接管"));
              }
              return req.getFinish()
                ? finishStream(message, req, botId, type)
                : pushDelta(message, req, botId, type);
            });
        })
        .otherwise(e -> {
          LOG.error("流式分片处理失败: streamId={} botId={}", req.getStreamId(), botId, e);
          return WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.INTERNAL_ERROR, "流式分片处理失败");
        });
    } catch (Exception e) {
      LOG.error("StreamPublishReq 解码失败", e);
      type.set("unknown");
      return Future.succeededFuture(
        WireResponder.error(message, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.BAD_REQUEST, "分片格式错误"));
    }
  }

  /** delta 分片：累计字数校验后按服务端身份重建转推（body 字段不可信，不回显 ext） */
  private Future<ImMessage> pushDelta(ImMessage request, StreamProto.StreamChunk req,
                                      long botId, AtomicReference<String> type) {
    return stateStore.addBytes(req.getStreamId(), utf8Len(req.getDelta()), config.expectTtlMs())
      .compose(total -> {
        if (total < 0) {
          return Future.succeededFuture(
            WireResponder.error(request, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.NOT_FOUND, "流不存在或已过期"));
        }
        if (total > config.maxStreamBytes()) {
          // 累计超限：整条流作废（登记清理，后续 finish 一并拒绝），防止异常 bot 无限推流
          type.set("oversize");
          return stateStore.clear(req.getStreamId())
            .otherwise(v -> null)
            .map(v -> WireResponder.error(request, CMD_STREAM_PUBLISH_RESP_VALUE,
              ErrorCode.BAD_REQUEST, "流累计内容超限，整条流已作废"));
        }
        byte[] body = StreamProto.StreamChunk.newBuilder()
          .setStreamId(req.getStreamId())
          .setSenderId(botId)
          .setRecipientId(req.getRecipientId())
          .setSeqNo(req.getSeqNo())
          .setDelta(req.getDelta())
          .setKindValue(req.getKindValue())
          .setMsgType(req.getMsgType())
          .setCreatedAt(System.currentTimeMillis())
          .build()
          .toByteArray();
        pushRouter.push(new PushEnvelope(String.valueOf(req.getRecipientId()), CMD_STREAM_NOTIFY_VALUE, body));
        LOG.debug("StreamNotify pushed: streamId={} seqNo={} recipientId={}",
          req.getStreamId(), req.getSeqNo(), req.getRecipientId());
        return Future.succeededFuture(buildResp(request, 0, "accepted", req.getStreamId(), null));
      });
  }

  /**
   * 收尾：以 stream_id 为 messageId 取收件人 seq 落一条正式 C2C 消息。
   * 登记在落库成功后才清理——seq 取号或落库失败时 bot 可携带同一 stream_id 重试
   * finish（saveIdempotent 按主键幂等，重试命中后查回原消息回填 seq）。
   */
  private Future<ImMessage> finishStream(ImMessage request, StreamProto.StreamChunk req,
                                         long botId, AtomicReference<String> type) {
    long now = System.currentTimeMillis();
    int msgType = ALLOWED_MSG_TYPES.contains(req.getMsgType()) ? req.getMsgType() : MSG_TYPE_TEXT_VALUE;
    return seqClient.fetchNextSequence(req.getRecipientId())
      .compose(seq -> {
        MessageRecord record = MessageRecord.builder()
          .id(req.getStreamId())
          .senderId(botId)
          .recipientId(req.getRecipientId())
          .conversationId(MessageRecord.buildConversationId(botId, req.getRecipientId()))
          .msgType(msgType)
          .content(req.getFullText())
          .seq(seq)
          .status(0)
          .createdAt(now)
          // 幂等键取 stream_id：finish 重试（如同 C2C 客户端重试）查回同一条消息
          .clientMsgId(req.getStreamId())
          .build();
        return messageRepo.saveIdempotent(record)
          .compose(inserted -> {
            if (inserted) {
              LOG.info("流式收尾落库: streamId={} recipientId={} seq={} bytes={}",
                req.getStreamId(), req.getRecipientId(), seq, utf8Len(req.getFullText()));
              return stateStore.clear(req.getStreamId()).otherwise(v -> null)
                .map(v -> buildResp(request, 0, "success", req.getStreamId(), seq));
            }
            // finish 重试命中幂等：查回原消息返回原始 seq
            return messageRepo.findBySenderAndClientMsgId(botId, req.getStreamId())
              .compose(existing -> stateStore.clear(req.getStreamId()).otherwise(v -> null)
                .map(v -> {
                  if (existing == null) {
                    LOG.warn("流式收尾幂等跳过但查回失败: streamId={}", req.getStreamId());
                    return buildResp(request, 0, "success", req.getStreamId(), null);
                  }
                  return buildResp(request, 0, "success", req.getStreamId(), existing.getSeq());
                }));
          });
      })
      .otherwise(e -> {
        LOG.error("流式收尾失败（登记保留，可重试 finish）: streamId={}", req.getStreamId(), e);
        type.set("finish_fail");
        return WireResponder.error(request, CMD_STREAM_PUBLISH_RESP_VALUE, ErrorCode.INTERNAL_ERROR,
          "收尾落库失败，可重试 finish");
      });
  }

  private ImMessage buildResp(ImMessage request, int code, String msg, long streamId, Long seq) {
    StreamProto.StreamPublishResp.Builder builder = StreamProto.StreamPublishResp.newBuilder()
      .setCode(code)
      .setMessage(msg)
      .setStreamId(streamId)
      .setServerTime(System.currentTimeMillis());
    if (seq != null) {
      builder.setSeq(seq);
    }
    return WireResponder.reply(request, CMD_STREAM_PUBLISH_RESP_VALUE, builder.build());
  }

  /** 发送者身份只取网关覆写的会话头（bot 上行时即 bot 的登录身份） */
  private long resolveBotId(ImMessage message) {
    String header = WireResponder.userId(message);
    if (header == null || header.isEmpty()) {
      return 0;
    }
    try {
      return Long.parseLong(header);
    } catch (NumberFormatException e) {
      return 0;
    }
  }

  private static int utf8Len(String s) {
    return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
  }
}
