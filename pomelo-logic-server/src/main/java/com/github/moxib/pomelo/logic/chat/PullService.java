package com.github.moxib.pomelo.logic.chat;

import com.github.moxib.pomelo.logic.media.MediaUrlSigner;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.logic.model.MessageRecord;
import com.github.moxib.pomelo.logic.model.UserIdInfo;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.pull.PullProto;
import com.google.protobuf.ByteString;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;

public class PullService {

  private static final Logger LOG = LoggerFactory.getLogger(PullService.class);

  private final MessageRepository messageRepo;
  private final MediaUrlSigner mediaUrlSigner;
  private final int defaultPullLimit;
  private final int maxPullLimit;

  public PullService(MessageRepository messageRepo, MediaUrlSigner mediaUrlSigner) {
    this.messageRepo = messageRepo;
    this.mediaUrlSigner = mediaUrlSigner;
    this.defaultPullLimit = ConfigHolder.getInt("message.pullLimit", 50);
    this.maxPullLimit = ConfigHolder.getInt("message.maxPullLimit", 200);
  }

  public Future<ImMessage> process(ImMessage message) {
    PomeloMetrics.counter("im.pull.request.total").increment();
    try {
      PullProto.PullReq req = WireResponder.parseBody(message, PullProto.PullReq.parser());
      // 身份只信 gateway 规范化后的 varHeader；body 中的 userId 一律忽略（防伪造拉取他人信箱）
      String userId = WireResponder.userId(message);
      String headerPeerId = message.getVarHeaders() != null ? message.getVarHeaders().get("peerId") : null;
      String peerId = headerPeerId != null && !headerPeerId.isEmpty() && !"0".equals(headerPeerId) ? headerPeerId : null;
      long cursor = req.getSeq();
      int limit = WireResponder.resolvePullLimit(req.getLimit(), defaultPullLimit, maxPullLimit);

      if (userId == null || userId.isEmpty()) {
        return Future.succeededFuture(WireResponder.error(message, CMD_PULL_RESP_VALUE, ErrorCode.UNAUTHORIZED, "未认证用户"));
      }

      final boolean isHistoryPull = peerId != null;

      long resolvedUserId = Long.parseLong(userId);
      long resolvedPeerId = peerId != null ? Long.parseLong(peerId) : 0;

      if (isHistoryPull) {
        LOG.info("拉取会话历史: userId={}({}) peerId={}({}) beforeTime={} beforeId={} limit={}",
          userId, resolvedUserId, peerId, resolvedPeerId, cursor, req.getBeforeId(), limit);
        String conversationId = MessageRecord.buildConversationId(resolvedUserId, resolvedPeerId);
        return messageRepo.pullConversation(conversationId, cursor, req.getBeforeId(), limit)
            .compose(records -> sendPullResp(message, records, limit));
      } else if (req.getIncludeRead()) {
        LOG.info("全量同步拉取（含已读）: userId={}({}) sinceSeq={} limit={}",
          userId, resolvedUserId, cursor, limit);
        return messageRepo.pullSinceSeq(resolvedUserId, cursor, limit)
          .compose(records -> sendPullResp(message, records, limit));
      } else {
        LOG.info("拉取离线消息: userId={}({}) sinceSeq={} limit={}",
          userId, resolvedUserId, cursor, limit);
        return messageRepo.pullPending(resolvedUserId, cursor, limit)
          .compose(records -> sendPullResp(message, records, limit));
      }
    } catch (Exception e) {
      LOG.error("处理拉取请求失败", e);
      return Future.succeededFuture(WireResponder.error(message, CMD_PULL_RESP_VALUE, ErrorCode.INTERNAL_ERROR, "拉取消息失败，请稍后重试"));
    }
  }

  private Future<ImMessage> sendPullResp(ImMessage request, List<MessageRecord> records, int limit) {
    if (records == null || records.isEmpty()) {
      return Future.succeededFuture(buildPullResp(request, null, limit, Collections.emptyMap()));
    }
    Set<Long> numericIds = new HashSet<>();
    for (MessageRecord r : records) {
      numericIds.add(r.getSenderId());
      numericIds.add(r.getRecipientId());
    }
    return messageRepo.findUserIdsByIds(new ArrayList<>(numericIds))
      .compose(idToInfo -> Future.succeededFuture(buildPullResp(request, records, limit, idToInfo)))
      .recover(err -> {
        LOG.warn("批量查用户信息失败: {}", err.getMessage());
        return Future.succeededFuture(buildPullResp(request, records, limit, Collections.emptyMap()));
      });
  }

  private ImMessage buildPullResp(ImMessage request, List<MessageRecord> records, int limit,
                                   Map<Long, UserIdInfo> idToInfo) {
    PullProto.PullResp.Builder resp = PullProto.PullResp.newBuilder()
      .setCode(0).setMessage("success")
      .setHasMore(records != null && records.size() >= limit);
    if (records != null) {
      for (MessageRecord r : records) {
        UserIdInfo senderInfo = idToInfo.get(r.getSenderId());
        UserIdInfo recipientInfo = idToInfo.get(r.getRecipientId());
        String signedContent = mediaUrlSigner.signContent(r.getMsgType(), r.getContent());
        CommonProto.MessageContent.Builder mc = CommonProto.MessageContent.newBuilder()
          .setMsgTypeValue(r.getMsgType())
          .setContent(ByteString.copyFromUtf8(signedContent != null ? signedContent : ""))
          .setTimestamp(r.getCreatedAt());
        mc.putExt("id", String.valueOf(r.getId()));
        mc.putExt("senderId", senderInfo != null ? senderInfo.userId() : String.valueOf(r.getSenderId()));
        mc.putExt("recipientId", recipientInfo != null ? recipientInfo.userId() : String.valueOf(r.getRecipientId()));
        if (senderInfo != null && senderInfo.userName() != null) {
          mc.putExt("senderUserName", senderInfo.userName());
        }
        if (senderInfo != null && senderInfo.nickname() != null) {
          mc.putExt("senderNickname", senderInfo.nickname());
        }
        mc.putExt("seq", String.valueOf(r.getSeq()));
        // 携带消息状态（0=已发送, 1=已送达, 2=已读），供 include_read=true 同步拉取时区分未读数
        mc.putExt("status", String.valueOf(r.getStatus()));
        // clientMsgId 供多端/重连场景与本地乐观气泡合并去重
        if (r.getClientMsgId() != 0) {
          mc.putExt("clientMsgId", String.valueOf(r.getClientMsgId()));
        }
        resp.addMessages(mc);
      }
    }
    return WireResponder.reply(request, CMD_PULL_RESP_VALUE, resp.build());
  }
}
