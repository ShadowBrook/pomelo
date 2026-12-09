package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.infrastructure.GroupMemberContext;
import com.github.moxib.pomelo.logic.infrastructure.GroupMsgReader;
import com.github.moxib.pomelo.logic.infrastructure.GroupMsgWithSender;
import com.github.moxib.pomelo.logic.infrastructure.GroupRepository;
import com.github.moxib.pomelo.logic.model.GroupInfo;
import com.github.moxib.pomelo.logic.model.GroupMemberRecord;
import com.github.moxib.pomelo.model.PushEnvelope;
import com.github.moxib.pomelo.proto.group.GroupMgmtProto;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_GROUP_INVITE_REQ_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("群邀请权限与人数上限")
class GroupInviteTest {

  private static final long GROUP_ID = 500L;
  private static final long OWNER_ID = 100L;
  private static final long ADMIN_ID = 101L;
  private static final long MEMBER_ID = 102L;
  private static final long TARGET_ID = 200L;

  private Vertx vertx;
  private FakeGroupRepo repo;
  private final List<PushEnvelope> pushes = new ArrayList<>();
  private GroupManagementService service;

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
    repo = new FakeGroupRepo();
    service = new GroupManagementService(new PushRouter(vertx) {
      @Override
      public void push(PushEnvelope env) {
        pushes.add(env);
      }
    }, repo, new SnowflakeIdGenerator(1), null, null);
  }

  @AfterEach
  void tearDown() {
    if (vertx != null) {
      vertx.close();
    }
  }

  @Test
  @DisplayName("普通成员不能邀请")
  void memberCannotInvite() throws Exception {
    repo.members = List.of(member(OWNER_ID, 2), member(MEMBER_ID, 0));

    int code = inviteCode(MEMBER_ID, TARGET_ID);

    assertNotEquals(0, code);
    assertFalse(repo.added);
    assertEquals(0, pushes.size());
  }

  @Test
  @DisplayName("管理员可邀请，成功入群并推送")
  void adminCanInvite() throws Exception {
    repo.members = List.of(member(OWNER_ID, 2), member(ADMIN_ID, 1));

    int code = inviteCode(ADMIN_ID, TARGET_ID);

    assertEquals(0, code);
    assertTrue(repo.added);
    assertEquals(2, pushes.size(), "变更通知推给全体成员");
  }

  @Test
  @DisplayName("群成员已满时拒绝邀请")
  void fullGroupRejected() throws Exception {
    repo.group = group(2);
    repo.members = List.of(member(OWNER_ID, 2), member(ADMIN_ID, 1));

    int code = inviteCode(OWNER_ID, TARGET_ID);

    assertNotEquals(0, code);
    assertFalse(repo.added);
  }

  @Test
  @DisplayName("目标用户不存在时拒绝邀请")
  void unknownTargetRejected() throws Exception {
    repo.members = List.of(member(OWNER_ID, 2));
    repo.targetExists = false;

    int code = inviteCode(OWNER_ID, TARGET_ID);

    assertNotEquals(0, code);
    assertFalse(repo.added);
  }

  private int inviteCode(long operatorId, long targetId) throws Exception {
    GroupMgmtProto.InviteToGroupReq body = GroupMgmtProto.InviteToGroupReq.newBuilder()
      .setGroupId(GROUP_ID)
      .setUserId(targetId)
      .build();
    Map<String, String> headers = new HashMap<>();
    headers.put("userId", String.valueOf(operatorId));
    ImMessage req = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER).version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0).cmd(CMD_GROUP_INVITE_REQ_VALUE).messageId("m-1")
      .body(body.toByteArray()).varHeaders(headers).build();
    ImMessage resp = service.process(req)
      .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    return GroupMgmtProto.InviteToGroupResp.parseFrom(resp.getBody()).getCode();
  }

  private static GroupMemberRecord member(long userId, int role) {
    return GroupMemberRecord.builder().groupId(GROUP_ID).userId(userId)
      .userName("u" + userId).nickname("n" + userId).role(role).joinedAt(1L).build();
  }

  private static GroupInfo group(int maxMembers) {
    return GroupInfo.builder().id(GROUP_ID).name("g").avatar("").description("")
      .ownerId(OWNER_ID).memberCount(0).maxMembers(maxMembers)
      .createdAt(1L).updatedAt(1L).build();
  }

  private static class FakeGroupRepo implements GroupRepository {
    List<GroupMemberRecord> members = List.of();
    GroupInfo group = group(200);
    boolean targetExists = true;
    boolean added;

    @Override public Future<GroupInfo> findById(long id) { return Future.succeededFuture(group); }
    @Override public Future<List<GroupMemberRecord>> findMembers(long groupId) { return Future.succeededFuture(members); }
    @Override public Future<Boolean> userExists(long userId) { return Future.succeededFuture(targetExists); }
    @Override public Future<Boolean> isFriend(long userId1, long userId2) { return Future.succeededFuture(true); }
    @Override public Future<Boolean> addMemberIfCapacity(long id, long groupId, long userId, int role, long now) {
      added = true;
      return Future.succeededFuture(true);
    }

    @Override public Future<GroupMemberContext> getGroupMemberContext(long g, long u) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Void> createGroup(GroupInfo g) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<List<GroupInfo>> findGroupsByUserId(long userId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Void> addMember(long id, long groupId, long userId, int role, long now) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Void> removeMember(long groupId, long userId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Integer> transferOwnership(long groupId, long fromOwnerId, long toUserId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Integer> dissolveGroup(long groupId, long ownerId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Integer> updateGroupInfo(long groupId, String name, String description) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Boolean> isMember(long groupId, long userId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Boolean> isMuted(long groupId, long userId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Void> updateLastReadSeq(long groupId, long userId, long seq) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Boolean> saveMessage(long id, long groupId, long sender, int msgType, String content, String ext, long seq, long createdAt, long clientMsgId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<GroupMsgWithSender> findByGroupSenderAndClientMsgId(long groupId, long sender, long clientMsgId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<List<GroupMsgWithSender>> pullMessages(long groupId, long cursor, int limit, boolean backward) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<Map<Long, Long>> findMemberReadStates(long groupId) { return Future.failedFuture(new UnsupportedOperationException()); }
    @Override public Future<List<GroupMsgReader>> findMsgReaders(long groupId, long seq) { return Future.failedFuture(new UnsupportedOperationException()); }
  }
}
