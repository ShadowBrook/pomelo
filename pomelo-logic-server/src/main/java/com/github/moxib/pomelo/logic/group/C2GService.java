package com.github.moxib.pomelo.logic.group;

import com.github.moxib.pomelo.logic.media.MediaKeyGuard;
import com.github.moxib.pomelo.logic.media.MediaUrlSigner;
import com.github.moxib.pomelo.logic.moderation.ContentFilter;
import com.github.moxib.pomelo.logic.shared.MessageExtCodec;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.chat.MessageRepository;
import com.github.moxib.pomelo.logic.model.GroupMemberRecord;
import com.github.moxib.pomelo.logic.model.GroupMsgContext;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.group.GroupProto;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import com.google.protobuf.ByteString;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_TEXT_VALUE;

public class C2GService {

  private static final Logger LOG = LoggerFactory.getLogger(C2GService.class);

  private static final int DEFAULT_LARGE_GROUP_THRESHOLD = 500;

  private final PushRouter pushRouter;
  private final GroupRepository groupRepo;
  private final GroupMemberContextCache memberCtxCache;
  private final SeqClientService seqClient;
  private final SnowflakeIdGenerator snowflake;
  private final MediaUrlSigner mediaUrlSigner;
  private final int largeGroupThreshold;
  private final ContentFilter contentFilter;

  public C2GService(Vertx vertx, PushRouter pushRouter, GroupRepository groupRepo,
                    SeqClientService seqClient, SnowflakeIdGenerator snowflake,
                    MediaUrlSigner mediaUrlSigner) {
    this(pushRouter, groupRepo, new GroupMemberContextCache(vertx, groupRepo), seqClient, snowflake, mediaUrlSigner);
  }

  public C2GService(PushRouter pushRouter, GroupRepository groupRepo, GroupMemberContextCache memberCtxCache,
                    SeqClientService seqClient, SnowflakeIdGenerator snowflake,
                    MediaUrlSigner mediaUrlSigner) {
    this(pushRouter, groupRepo, memberCtxCache, seqClient, snowflake, mediaUrlSigner,
      ConfigHolder.getInt("group.largePushThreshold", DEFAULT_LARGE_GROUP_THRESHOLD));
  }

  C2GService(PushRouter pushRouter, GroupRepository groupRepo, GroupMemberContextCache memberCtxCache,
             SeqClientService seqClient, SnowflakeIdGenerator snowflake,
             MediaUrlSigner mediaUrlSigner, int largeGroupThreshold) {
    this(pushRouter, groupRepo, memberCtxCache, seqClient, snowflake, mediaUrlSigner,
      largeGroupThreshold, ContentFilter.disabled());
  }

  public C2GService(PushRouter pushRouter, GroupRepository groupRepo, GroupMemberContextCache memberCtxCache,
                    SeqClientService seqClient, SnowflakeIdGenerator snowflake,
                    MediaUrlSigner mediaUrlSigner, ContentFilter contentFilter) {
    this(pushRouter, groupRepo, memberCtxCache, seqClient, snowflake, mediaUrlSigner,
      ConfigHolder.getInt("group.largePushThreshold", DEFAULT_LARGE_GROUP_THRESHOLD), contentFilter);
  }

  C2GService(PushRouter pushRouter, GroupRepository groupRepo, GroupMemberContextCache memberCtxCache,
             SeqClientService seqClient, SnowflakeIdGenerator snowflake,
             MediaUrlSigner mediaUrlSigner, int largeGroupThreshold, ContentFilter contentFilter) {
    this.pushRouter = pushRouter;
    this.groupRepo = groupRepo;
    this.memberCtxCache = memberCtxCache;
    this.seqClient = seqClient;
    this.snowflake = snowflake;
    this.mediaUrlSigner = mediaUrlSigner;
    this.largeGroupThreshold = largeGroupThreshold;
    this.contentFilter = contentFilter == null ? ContentFilter.disabled() : contentFilter;
  }

  public Future<ImMessage> process(ImMessage message) {
    try {
      Map<String, String> varHeaders = message.getVarHeaders();
      String senderUserId = varHeaders != null ? varHeaders.get("userId") : null;
      String senderUserName = varHeaders != null ? varHeaders.get("userName") : null;
      String senderNickname = varHeaders != null ? varHeaders.get("nickname") : null;

      GroupProto.C2GReq req = WireResponder.parseBody(message, GroupProto.C2GReq.parser());
      long numericGroupId = req.getGroupId();
      if (numericGroupId <= 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
          ErrorCode.BAD_REQUEST, "groupId 不能为空"));
      }
      if (!req.hasMessage()) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
          ErrorCode.BAD_REQUEST, "message 不能为空"));
      }
      CommonProto.MessageContent msg = req.getMessage();
      String content = msg.getContent().toStringUtf8();
      int msgType = msg.getMsgTypeValue();
      String extJson = null;
      if (msg.getExtCount() > 0) {
        JsonObject o = new JsonObject();
        msg.getExtMap().forEach(o::put);
        extJson = o.encode();
      }
      final String fExt = extJson;
      long clientMsgId = WireResponder.parseClientMsgId(req.getMessageId(), message.getMessageId());
      if (clientMsgId == 0) {
        // 兜底用 Snowflake 而非墙钟毫秒：毫秒级兜底会在同毫秒内碰撞，
        // 触发唯一键冲突被吞、消息静默丢失（详见 WireResponder#parseClientMsgId）
        clientMsgId = snowflake.nextId();
      }

      if (senderUserId == null || senderUserId.isEmpty()) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
          ErrorCode.UNAUTHORIZED, "未认证用户"));
      }

      long senderNumericId = Long.parseLong(senderUserId);
      if (senderNumericId == 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
          ErrorCode.UNAUTHORIZED, "发送者不存在"));
      }

      // 媒体对象归属校验：不校验则任意群成员可借群消息给他人对象换取下载链接
      String mediaError = MediaKeyGuard.validate(msgType, content, senderUserId);
      if (mediaError != null) {
        return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE, ErrorCode.BAD_REQUEST, mediaError));
      }

      // 敏感词过滤（仅对文本/Markdown 消息执行）
      if (msgType == MSG_TYPE_TEXT_VALUE || msgType == MSG_TYPE_MARKDOWN_VALUE) {
        ContentFilter.Result filtered = contentFilter.filter(content);
        if (filtered.blocked()) {
          return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE, ErrorCode.FORBIDDEN, "消息包含敏感内容，已拒绝发送"));
        }
        content = filtered.output();
      }

      final String fSenderUserName = senderUserName;
      final String fSenderNickname = senderNickname;
      final String fContent = content;
      final int fMsgType = msgType;
      final long fClientMsgId = clientMsgId;

      // Caffeine 缓存群上下文（5s TTL），未命中时单次 DB 查询
      return memberCtxCache.get(numericGroupId, senderNumericId).compose(gctx -> {
        if (!gctx.groupExists()) {
          return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
            ErrorCode.NOT_FOUND, "群不存在"));
        }
        if (!gctx.isMember()) {
          return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
            ErrorCode.UNAUTHORIZED, "你不是该群成员"));
        }
        if (gctx.isMuted()) {
          return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
            ErrorCode.UNAUTHORIZED, "你已被禁言"));
        }

        GroupMsgContext ctx = GroupMsgContext.builder()
          .messageId(fClientMsgId)
          .groupId(numericGroupId)
          .groupName(gctx.groupName())
          .senderUserId(senderNumericId)
          .senderUserName(fSenderUserName)
          .senderNickname(fSenderNickname)
          .msgType(fMsgType)
          .content(fContent)
          .ext(fExt)
          .timestamp(System.currentTimeMillis())
          .build();

        return doSend(ctx, senderNumericId, numericGroupId)
          .map(result -> buildC2GResponse(message, result));
      });
    } catch (Exception e) {
      LOG.error("C2G 消息处理失败", e);
      return Future.succeededFuture(WireResponder.error(message, CMD_C2G_RESP_VALUE,
        ErrorCode.BAD_REQUEST, "消息格式错误"));
    }
  }

  private Future<C2GRespResult> doSend(GroupMsgContext ctx, long senderNumericId, long internalGroupId) {
    // 业务指标：完成回调里 record（方法返回 ≠ 处理完成），见 docs/2026-09-17-im-metrics-plan.md
    long startNanos = System.nanoTime();
    return doSendInternal(ctx, senderNumericId, internalGroupId)
      .onComplete(ar -> {
        PomeloMetrics.histogramTimer("im.message.process.latency", "type", "c2g")
          .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        PomeloMetrics.counter("im.message.sent.total", "type", "c2g",
          "result", ar.succeeded() ? "ok" : "fail").increment();
      });
  }

  private Future<C2GRespResult> doSendInternal(GroupMsgContext ctx, long senderNumericId, long internalGroupId) {
    long snowflakeId = snowflake.nextId();
    return seqClient.fetchNextSequence(internalGroupId)
      .compose(seq -> {
        long now = System.currentTimeMillis();

        return groupRepo.saveMessage(snowflakeId, internalGroupId, senderNumericId,
            ctx.getMsgType(), ctx.getContent(), ctx.getExt(), seq, now, ctx.getMessageId())
          .compose(inserted -> {
            if (inserted) {
              pushToGroupMembers(ctx, internalGroupId, seq, snowflakeId);
              return Future.succeededFuture(new C2GRespResult(0, "success", snowflakeId, ctx.getGroupId(), seq, now));
            }
            // 幂等唯一键 (group_id, sender_id, client_msg_id) 冲突：客户端重试。
            // 唯一约束保证原子——并发重试也只落一行，此处查回原消息返回
            return groupRepo.findByGroupSenderAndClientMsgId(internalGroupId, senderNumericId, ctx.getMessageId())
              .compose(existing -> {
                if (existing == null) {
                  // 唯一键冲突却查不到原消息：不能返回未落库的 id/seq 冒充成功，让客户端重试
                  LOG.error("C2G 幂等回查失败: groupId={} senderId={} clientMsgId={}",
                    internalGroupId, senderNumericId, ctx.getMessageId());
                  return Future.succeededFuture(new C2GRespResult(
                    ErrorCode.INTERNAL_ERROR.getCode(), "消息写入冲突且回查失败，请重试",
                    0L, ctx.getGroupId(), 0L, 0L));
                }
                LOG.info("C2G 重试命中幂等: groupId={} senderId={} clientMsgId={} existingId={}",
                  internalGroupId, senderNumericId, ctx.getMessageId(), existing.getId());
                return Future.succeededFuture(new C2GRespResult(0, "success",
                  existing.getId(), ctx.getGroupId(), existing.getSeq(), existing.getCreatedAt()));
              });
          });
      });
  }

  private void pushToGroupMembers(GroupMsgContext ctx, long internalGroupId, long seq, long snowflakeId) {
    memberCtxCache.getMemberIds(internalGroupId).onSuccess(memberIds -> {
      boolean syncOnly = largeGroupThreshold > 0 && memberIds.size() > largeGroupThreshold;
      byte[] body = syncOnly
        ? buildC2GSyncSignalBody(ctx, seq, snowflakeId)
        : buildC2GNotifyBody(ctx, seq, snowflakeId);
      PomeloMetrics.counter("im.group.push.mode.total", "mode", syncOnly ? "sync_only" : "full").increment();
      // 发送者也在推送目标内（多端同步）：发送者的其余端靠 clientMsgId
      // 与乐观气泡合并去重，发起端不会出现重复气泡
      pushRouter.pushBatch(memberIds.stream().map(String::valueOf).toList(), CMD_C2G_NOTIFY_VALUE, body);
      LOG.debug("C2GNotify 推送完成: groupId={} memberCount={} seq={} syncOnly={}",
        ctx.getGroupId(), memberIds.size(), seq, syncOnly);
    }).onFailure(e -> LOG.warn("获取群成员失败 groupId={}: {}", internalGroupId, e.getMessage()));
  }

  /**
   * 超大群读扩散轻量信令：省略正文、扩展字段与媒体预签名 URL，
   * 客户端收到 sync_only=true 后按需调用 CMD_GROUP_PULL_MSG_REQ 拉取完整消息。
   */
  static byte[] buildC2GSyncSignalBody(GroupMsgContext ctx, long seq, long snowflakeId) {
    return GroupProto.C2GNotify.newBuilder()
      .setSenderId(ctx.getSenderUserId())
      .setGroupId(ctx.getGroupId())
      .setName(ctx.getGroupName() != null ? ctx.getGroupName() : "")
      .setSeq(seq)
      .setMessageId(snowflakeId)
      .setClientMsgId(ctx.getMessageId())
      .setSyncOnly(true)
      .build()
      .toByteArray();
  }

  private byte[] buildC2GNotifyBody(GroupMsgContext ctx, long seq, long snowflakeId) {
    String signedContent = mediaUrlSigner.signContent(ctx.getMsgType(), ctx.getContent());
    CommonProto.MessageContent.Builder msgContentBuilder = CommonProto.MessageContent.newBuilder()
      .setMsgTypeValue(ctx.getMsgType())
      .setContent(ByteString.copyFromUtf8(signedContent != null ? signedContent : ""))
      .setTimestamp(ctx.getTimestamp());
    if (ctx.getSenderUserName() != null && !ctx.getSenderUserName().isEmpty()) {
      msgContentBuilder.putExt("senderUserName", ctx.getSenderUserName());
    }
    if (ctx.getSenderNickname() != null && !ctx.getSenderNickname().isEmpty()) {
      msgContentBuilder.putExt("senderNickname", ctx.getSenderNickname());
    }
    // 客户端扩展元数据（如 @ 提及）随通知原样下发
    MessageExtCodec.inject(msgContentBuilder, ctx.getExt());
    return GroupProto.C2GNotify.newBuilder()
      .setSenderId(ctx.getSenderUserId())
      .setGroupId(ctx.getGroupId())
      .setMessage(msgContentBuilder)
      .setName(ctx.getGroupName() != null ? ctx.getGroupName() : "")
      .setSeq(seq)
      .setMessageId(snowflakeId)
      .setClientMsgId(ctx.getMessageId())
      .build()
      .toByteArray();
  }

  private ImMessage buildC2GResponse(ImMessage request, C2GRespResult result) {
    GroupProto.C2GResp respBody = GroupProto.C2GResp.newBuilder()
      .setCode(result.code()).setMessage(result.message())
      .setMessageId(result.messageId()).setGroupId(result.groupId())
      .setServerTime(result.serverTime()).setSeq(result.seq())
      .build();
    return WireResponder.reply(request, CMD_C2G_RESP_VALUE, respBody);
  }

  private record C2GRespResult(int code, String message, long messageId,
                                long groupId, long seq, long serverTime) {}
}
