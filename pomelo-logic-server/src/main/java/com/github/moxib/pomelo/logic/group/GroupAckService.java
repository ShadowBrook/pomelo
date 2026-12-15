package com.github.moxib.pomelo.logic.group;

import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.chat.MessageRepository;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.proto.group.GroupMgmtProto;
import io.vertx.core.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;

public class GroupAckService {

  private static final Logger LOG = LoggerFactory.getLogger(GroupAckService.class);

  private final GroupRepository groupRepo;

  public GroupAckService(GroupRepository groupRepo, MessageRepository messageRepo) {
    this.groupRepo = groupRepo;
  }

  public Future<ImMessage> process(ImMessage message) {
    try {
      String userId = WireResponder.userId(message);
      if (userId == null || userId.isEmpty()) {
        return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
          ErrorCode.UNAUTHORIZED, "未认证用户"));
      }

      GroupMgmtProto.GroupAckReq req = WireResponder.parseBody(message, GroupMgmtProto.GroupAckReq.parser());
      long numericGroupId = req.getGroupId();
      if (numericGroupId <= 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
          ErrorCode.BAD_REQUEST, "groupId 不能为空"));
      }
      long lastReadSeq = req.getLastReadSeq();

      long numericId = Long.parseLong(userId);
      if (numericId == 0) {
        return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
          ErrorCode.UNAUTHORIZED, "用户不存在"));
      }

      LOG.debug("群 ACK: userId={} groupId={} lastReadSeq={}", userId, numericGroupId, lastReadSeq);
      return groupRepo.findById(numericGroupId).compose(group -> {
        if (group == null) {
          return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
            ErrorCode.NOT_FOUND, "群不存在"));
        }
        return groupRepo.isMember(numericGroupId, numericId).compose(isMember -> {
          if (!isMember) {
            return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
              ErrorCode.UNAUTHORIZED, "你不是该群成员"));
          }
          return groupRepo.updateLastReadSeq(numericGroupId, numericId, lastReadSeq)
            .map(v -> WireResponder.reply(message, CMD_GROUP_ACK_RESP_VALUE,
              GroupMgmtProto.GroupAckResp.newBuilder()
                .setCode(0).setMessage("success").build()));
        });
      });
    } catch (Exception e) {
      LOG.error("群 ACK 处理失败", e);
      return Future.succeededFuture(WireResponder.error(message, CMD_GROUP_ACK_RESP_VALUE,
        ErrorCode.INTERNAL_ERROR, "群 ACK 处理失败"));
    }
  }
}
