package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.logic.ai.AiReplyService;
import com.github.moxib.pomelo.logic.ai.StreamService;
import com.github.moxib.pomelo.logic.media.MediaKeyGuard;
import com.github.moxib.pomelo.logic.media.MediaUrlSigner;
import com.github.moxib.pomelo.logic.moderation.ContentFilter;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.model.C2CReqContext;
import com.github.moxib.pomelo.logic.model.C2CRespResult;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.proto.chat.ChatProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import com.google.protobuf.ByteString;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_TEXT_VALUE;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public class C2CService {

  private static final Logger LOG = LoggerFactory.getLogger(C2CService.class);

  /** 单条消息正文最大字节数（256KB，防超长内容撑爆单行存储与内存） */
  private static final int MAX_CONTENT_BYTES = 262_144;

  private final PushRouter pushRouter;
  private final MessageRepository messageRepo;
  private final SeqClientService seqClient;
  private final SnowflakeIdGenerator snowflake;
  private final MediaUrlSigner mediaUrlSigner;
  // 流式回复协作方；null 表示本部署未装配流式通道（所有消息走普通路径）
  private final StreamService streamService;
  // 服务端 AI 代答（bot 进程离线时接管）；null 表示未启用
  private final AiReplyService aiReplyService;
  // 敏感词过滤器（未启用时放行）
  private final ContentFilter contentFilter;

  public C2CService(PushRouter pushRouter, MessageRepository messageRepo, SeqClientService seqClient,
                    SnowflakeIdGenerator snowflake, MediaUrlSigner mediaUrlSigner) {
    this(pushRouter, messageRepo, seqClient, snowflake, mediaUrlSigner, null);
  }

  public C2CService(PushRouter pushRouter, MessageRepository messageRepo, SeqClientService seqClient,
                    SnowflakeIdGenerator snowflake, MediaUrlSigner mediaUrlSigner, StreamService streamService) {
    this(pushRouter, messageRepo, seqClient, snowflake, mediaUrlSigner, streamService, null);
  }

  public C2CService(PushRouter pushRouter, MessageRepository messageRepo, SeqClientService seqClient,
                    SnowflakeIdGenerator snowflake, MediaUrlSigner mediaUrlSigner,
                    StreamService streamService, AiReplyService aiReplyService) {
    this(pushRouter, messageRepo, seqClient, snowflake, mediaUrlSigner, streamService, aiReplyService, ContentFilter.disabled());
  }

  public C2CService(PushRouter pushRouter, MessageRepository messageRepo, SeqClientService seqClient,
                    SnowflakeIdGenerator snowflake, MediaUrlSigner mediaUrlSigner,
                    StreamService streamService, AiReplyService aiReplyService,
                    ContentFilter contentFilter) {
    this.pushRouter = pushRouter;
    this.messageRepo = messageRepo;
    this.seqClient = seqClient;
    this.snowflake = snowflake;
    this.mediaUrlSigner = mediaUrlSigner;
    this.streamService = streamService;
    this.aiReplyService = aiReplyService;
    this.contentFilter = contentFilter == null ? ContentFilter.disabled() : contentFilter;
  }

  public Future<ImMessage> process(ImMessage message) {
    try {
      ChatProto.C2CReq req = WireResponder.parseBody(message, ChatProto.C2CReq.parser());
      CommonProto.MessageContent msg = req.getMessage();
      // 身份只信 gateway 规范化后的 varHeader；缺失即未认证，绝不回退读取 body 中的 senderId
      String senderUserId = WireResponder.userId(message);
      if (senderUserId == null || senderUserId.isEmpty()) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.UNAUTHORIZED, "未认证用户"));
      }
      long recipientId = req.getRecipientId();
      String content = msg.getContent().toStringUtf8();
      int msgType = msg.getMsgTypeValue();
      long clientMsgId = resolveClientMsgId(req.getMessageId(), message);
      long timestamp = msg.getTimestamp() != 0 ? msg.getTimestamp() : System.currentTimeMillis();

      if (recipientId == 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.NOT_FOUND, "接收者不存在"));
      }
      if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.BAD_REQUEST, "消息内容超过大小上限"));
      }

      Map<String, String> varHeaders = message.getVarHeaders();
      String senderUserName = varHeaders != null ? varHeaders.get("userName") : null;
      String senderNickname = varHeaders != null ? varHeaders.get("nickname") : null;

      long senderId = Long.parseLong(senderUserId);
      if (senderId == 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.UNAUTHORIZED, "发送者不存在"));
      }

      // 媒体对象归属校验：不校验则任意用户可借自发的消息给他人对象换取下载链接
      String mediaError = MediaKeyGuard.validate(msgType, content, senderUserId);
      if (mediaError != null) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.BAD_REQUEST, mediaError));
      }

      // 敏感词过滤（仅对文本/Markdown 消息执行）
      if (msgType == MSG_TYPE_TEXT_VALUE || msgType == MSG_TYPE_MARKDOWN_VALUE) {
        ContentFilter.Result filtered = contentFilter.filter(content);
        if (filtered.blocked()) {
          return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.FORBIDDEN, "消息包含敏感内容，已拒绝发送"));
        }
        content = filtered.output();
      }

      C2CReqContext ctx = C2CReqContext.builder()
        .messageId(clientMsgId)
        .senderId(senderId)
        .recipientId(recipientId)
        .senderUserName(senderUserName)
        .senderNickname(senderNickname)
        .msgType(msgType)
        .content(content)
        .timestamp(timestamp)
        .build();

      return doSend(ctx)
        .map(result -> buildC2CResponse(message, result));
    } catch (Exception e) {
      LOG.error("C2C 消息处理失败", e);
      return Future.succeededFuture(WireResponder.error(message, CMD_C2C_RESP_VALUE, ErrorCode.BAD_REQUEST, "消息格式错误"));
    }
  }

  private Future<C2CRespResult> doSend(C2CReqContext ctx) {
    // 业务指标：完成回调里 record（方法返回 ≠ 处理完成），见 docs/2026-09-17-im-metrics-plan.md
    long startNanos = System.nanoTime();
    return doSendInternal(ctx)
      .onComplete(ar -> {
        PomeloMetrics.histogramTimer("im.message.process.latency", "type", "c2c")
          .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        PomeloMetrics.counter("im.message.sent.total", "type", "c2c",
          "result", ar.succeeded() ? "ok" : "fail").increment();
      });
  }

  private Future<C2CRespResult> doSendInternal(C2CReqContext ctx) {
    long snowflakeId = snowflake.nextId();
    // 收件人是 bot 时预登记一条流（分配 stream_id 并写入预期表），登记必须先于
    // notify 推送完成——bot 可能在收到 C2CNotify 后立刻上行分片
    Future<Long> streamIdFuture = streamService != null
      ? streamService.prepareStream(ctx.getSenderId(), ctx.getRecipientId())
      : Future.succeededFuture(0L);
    return streamIdFuture.compose(streamId ->
      seqClient.fetchNextSequence(ctx.getRecipientId())
        .compose(seq -> {
          long now = System.currentTimeMillis();
          String convId = MessageRecord.buildConversationId(ctx.getSenderId(), ctx.getRecipientId());
          MessageRecord record = MessageRecord.builder()
            .id(snowflakeId)
            .senderId(ctx.getSenderId())
            .recipientId(ctx.getRecipientId())
            .conversationId(convId)
            .msgType(ctx.getMsgType())
            .content(ctx.getContent())
            .seq(seq)
            .status(0)
            .createdAt(now)
            .clientMsgId(ctx.getMessageId())
            .build();

          return messageRepo.save(record)
            .compose(inserted -> {
              if (inserted) {
                routeNotifyAndMaybeAnswer(record, ctx.getSenderUserName(), ctx.getSenderNickname(), streamId);
                return Future.succeededFuture(C2CRespResult.builder()
                  .code(0).message("success")
                  .messageId(snowflakeId)
                  .seq(seq).serverTime(now)
                  .build());
              }
              // 幂等唯一键 (sender_id, client_msg_id) 冲突：客户端重试。
              // 唯一约束保证原子——并发重试也只落一行，此处查回原消息返回
              return messageRepo.findBySenderAndClientMsgId(ctx.getSenderId(), ctx.getMessageId())
                .compose(existing -> {
                  if (existing == null) {
                    // 唯一键冲突却查不到原消息：不能返回未落库的 id/seq 冒充成功，让客户端重试
                    LOG.error("C2C 幂等回查失败: senderId={} clientMsgId={}",
                      ctx.getSenderId(), ctx.getMessageId());
                    return Future.succeededFuture(C2CRespResult.builder()
                      .code(ErrorCode.INTERNAL_ERROR.getCode())
                      .message("消息写入冲突且回查失败，请重试")
                      .build());
                  }
                  LOG.info("C2C 重试命中幂等: senderId={} clientMsgId={} existingId={}",
                    ctx.getSenderId(), ctx.getMessageId(), existing.getId());
                  return Future.succeededFuture(C2CRespResult.builder()
                    .code(0).message("success")
                    .messageId(existing.getId())
                    .seq(existing.getSeq()).serverTime(existing.getCreatedAt())
                    .build());
                });
            });
        }));
  }

  /**
   * 投递通知并与服务端代答协同：
   * 未启用代答或非 AI 文本消息时直接双向推送通知；
   * 启用代答时先做一次单一在线快照判定：
   *   - 判定 bot 离线：发送者回显立即发出，随后直接由服务端认领并代答（消除"推送时离线丢弃、判定时刚上线导致无人回复"的漏答窗口）；
   *   - 判定 bot 在线：此时已知 bot 有存活路由，立即向 bot 推送携带 stream_id 的通知；若推送后瞬间断线，还由 StreamStateStore.tryClaim 兜底防双答。
   */
  private void routeNotifyAndMaybeAnswer(MessageRecord record, String senderUserName,
                                         String senderNickname, long streamId) {
    int msgType = record.getMsgType();
    boolean eligibleForServerFallback = aiReplyService != null
      && streamId != 0
      && (msgType == MSG_TYPE_TEXT_VALUE || msgType == MSG_TYPE_MARKDOWN_VALUE);
    if (!eligibleForServerFallback) {
      publishC2CNotify(record, senderUserName, senderNickname, streamId);
      return;
    }

    byte[] body = buildC2CNotifyBody(record, senderUserName, senderNickname, streamId);
    // 发送者自己的多端回显无需等待 bot 在线判定，立即投递
    pushRouter.push(new PushEnvelope(String.valueOf(record.getSenderId()), CMD_C2C_NOTIFY_VALUE, body));

    aiReplyService.shouldAnswer(record.getRecipientId())
      .onSuccess(answer -> {
        if (answer) {
          LOG.info("bot 离线，服务端代答接管: botId={} userId={} streamId={}",
            record.getRecipientId(), record.getSenderId(), streamId);
          aiReplyService.answer(record.getRecipientId(), record.getSenderId(), streamId, record.getContent());
          return;
        }
        // 确认 bot 在线后再投递 C2CNotify，确保刚重连上线的 bot 不会漏收通知
        pushRouter.push(new PushEnvelope(String.valueOf(record.getRecipientId()), CMD_C2C_NOTIFY_VALUE, body));
      })
      .onFailure(e -> {
        LOG.warn("AI 代答判定失败，回退常规推送: streamId={}", streamId, e);
        pushRouter.push(new PushEnvelope(String.valueOf(record.getRecipientId()), CMD_C2C_NOTIFY_VALUE, body));
      });
  }

  private void publishC2CNotify(MessageRecord record, String senderUserName, String senderNickname, long streamId) {
    byte[] body = buildC2CNotifyBody(record, senderUserName, senderNickname, streamId);
    // 多端同步：收件人 + 发送者的全部在线端型各投一份。发送者发起端会同时收到
    // C2C_RESP 与本回推，客户端按 clientMsgId 与乐观气泡合并，不会出现重复气泡
    pushRouter.push(new PushEnvelope(String.valueOf(record.getRecipientId()), CMD_C2C_NOTIFY_VALUE, body));
    pushRouter.push(new PushEnvelope(String.valueOf(record.getSenderId()), CMD_C2C_NOTIFY_VALUE, body));
    LOG.debug("C2CNotify pushed: recipientId={} senderId={} msgId={} seq={}",
      record.getRecipientId(), record.getSenderId(), record.getId(), record.getSeq());
  }

  private byte[] buildC2CNotifyBody(MessageRecord record, String senderUserName, String senderNickname, long streamId) {
    String signedContent = mediaUrlSigner.signContent(record.getMsgType(), record.getContent());
    CommonProto.MessageContent.Builder msgContentBuilder = CommonProto.MessageContent.newBuilder()
      .setMsgTypeValue(record.getMsgType())
      .setContent(ByteString.copyFromUtf8(signedContent != null ? signedContent : ""))
      .setTimestamp(record.getCreatedAt());
    if (senderUserName != null && !senderUserName.isEmpty()) {
      msgContentBuilder.putExt("senderUserName", senderUserName);
    }
    if (senderNickname != null && !senderNickname.isEmpty()) {
      msgContentBuilder.putExt("senderNickname", senderNickname);
    }
    if (streamId != 0) {
      // 收件人是 bot：下发流式回复用的 stream_id（即收尾正式消息的 messageId）
      msgContentBuilder.putExt("stream_id", Long.toString(streamId));
    }
    ChatProto.C2CNotify notify = ChatProto.C2CNotify.newBuilder()
      .setSenderId(record.getSenderId())
      .setRecipientId(record.getRecipientId())
      .setMessage(msgContentBuilder)
      .setSeq(record.getSeq())
      .setMessageId(record.getId())
      .setClientMsgId(record.getClientMsgId())
      .build();
    return notify.toByteArray();
  }

  private ImMessage buildC2CResponse(ImMessage request, C2CRespResult result) {
    ChatProto.C2CResp respBody = ChatProto.C2CResp.newBuilder()
      .setCode(result.getCode()).setMessage(result.getMessage())
      .setMessageId(result.getMessageId()).setServerTime(result.getServerTime())
      .setSeq(result.getSeq()).build();
    return WireResponder.reply(request, CMD_C2C_RESP_VALUE, respBody);
  }

  /**
   * 幂等键兜底用 Snowflake 而非墙钟毫秒：毫秒级兜底会在同毫秒内碰撞，
   * 触发唯一键冲突被吞、消息静默丢失（详见 {@link WireResponder#parseClientMsgId}）。
   */
  private long resolveClientMsgId(long bodyMessageId, ImMessage message) {
    long cid = WireResponder.parseClientMsgId(bodyMessageId, message.getMessageId());
    return cid != 0 ? cid : snowflake.nextId();
  }
}
