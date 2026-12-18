package com.github.moxib.pomelo.logic.group;

import com.github.moxib.pomelo.logic.model.GroupMsgContext;
import com.github.moxib.pomelo.proto.group.GroupProto;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class C2GLargeGroupPushTest {

  @Test
  void syncSignalOmitsMessageContentAndSetsSyncOnlyFlag() throws Exception {
    GroupMsgContext ctx = GroupMsgContext.builder()
      .messageId(999L)
      .groupId(100L)
      .groupName("千人大群")
      .senderUserId(42L)
      .senderUserName("alice")
      .senderNickname("Alice")
      .msgType(1)
      .content("very-large-message-body-that-should-not-be-pushed")
      .ext("{\"mentioned_user_ids\":[1,2,3]}")
      .timestamp(1700000000L)
      .build();

    byte[] signal = C2GService.buildC2GSyncSignalBody(ctx, 88L, 12345L);
    GroupProto.C2GNotify notify = GroupProto.C2GNotify.parseFrom(signal);

    assertTrue(notify.getSyncOnly());
    assertFalse(notify.hasMessage());
    assertEquals(100L, notify.getGroupId());
    assertEquals(42L, notify.getSenderId());
    assertEquals(88L, notify.getSeq());
    assertEquals(12345L, notify.getMessageId());
    assertEquals(999L, notify.getClientMsgId());
  }
}
