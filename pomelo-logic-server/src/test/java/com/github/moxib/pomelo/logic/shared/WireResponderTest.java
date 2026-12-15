package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.ack.AckProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_ACK_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_ACK_RESP_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WireResponderTest {

  @Test
  void parseBodyDecodesValidAndEmptyPayloads() {
    AckProto.AckReq original = AckProto.AckReq.newBuilder()
      .addMessageIds(42L)
      .setAckTypeValue(CommonProto.AckType.SEEN_VALUE)
      .build();
    ImMessage msg = ImMessage.builder()
      .cmd(CMD_ACK_REQ_VALUE)
      .messageId("m-1")
      .body(original.toByteArray())
      .build();

    AckProto.AckReq parsed = WireResponder.parseBody(msg, AckProto.AckReq.parser());
    assertEquals(1, parsed.getMessageIdsCount());
    assertEquals(42L, parsed.getMessageIds(0));
    assertEquals(CommonProto.AckType.SEEN_VALUE, parsed.getAckTypeValue());

    ImMessage empty = ImMessage.builder().cmd(CMD_ACK_REQ_VALUE).body(null).build();
    assertEquals(0, WireResponder.parseBody(empty, AckProto.AckReq.parser()).getMessageIdsCount());
  }

  @Test
  void parseBodyRejectsMalformedProtobuf() {
    ImMessage bad = ImMessage.builder()
      .cmd(CMD_ACK_REQ_VALUE)
      .body(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF})
      .build();

    assertThrows(IllegalArgumentException.class,
      () -> WireResponder.parseBody(bad, AckProto.AckReq.parser()));
  }

  @Test
  void replyAndErrorBuildWireHeadersAndBody() throws Exception {
    ImMessage req = ImMessage.builder()
      .cmd(CMD_ACK_REQ_VALUE)
      .messageId("req-100")
      .varHeaders(Map.of("userId", "777"))
      .build();

    assertEquals("777", WireResponder.userId(req));
    assertNull(WireResponder.userId(ImMessage.builder().build()));

    ImMessage ok = WireResponder.reply(req, CMD_ACK_RESP_VALUE,
      AckProto.AckResp.newBuilder().setAckTypeValue(CommonProto.AckType.RECEIVED_VALUE).build());
    assertEquals(ImMessage.MAGIC_NUMBER, ok.getMagic());
    assertEquals(ImMessage.WIRE_PROTOCOL_VERSION, ok.getVersion());
    assertEquals((byte) 0, ok.getCodecId());
    assertEquals(CMD_ACK_RESP_VALUE, ok.getCmd());
    assertEquals("req-100", ok.getMessageId());
    assertEquals(CommonProto.AckType.RECEIVED_VALUE, AckProto.AckResp.parseFrom(ok.getBody()).getAckTypeValue());

    ImMessage err = WireResponder.error(req, CMD_ACK_RESP_VALUE, ErrorCode.BAD_REQUEST, "参数错误");
    CommonProto.ErrorBody errBody = CommonProto.ErrorBody.parseFrom(err.getBody());
    assertEquals(ErrorCode.BAD_REQUEST.getCode(), errBody.getCode());
    assertEquals("参数错误", errBody.getMessage());

    ImMessage defaultErr = WireResponder.error(req, CMD_ACK_RESP_VALUE, ErrorCode.UNAUTHORIZED, null);
    CommonProto.ErrorBody defaultBody = CommonProto.ErrorBody.parseFrom(defaultErr.getBody());
    assertNotNull(defaultBody.getMessage());
    assertEquals(ErrorCode.UNAUTHORIZED.getDefaultMessage(), defaultBody.getMessage());
  }

  @Test
  void resolvePullLimitClampsNonPositiveAndUpperBound() {
    assertEquals(50, WireResponder.resolvePullLimit(0, 50, 200));
    assertEquals(50, WireResponder.resolvePullLimit(-10, 50, 200));
    assertEquals(80, WireResponder.resolvePullLimit(80, 50, 200));
    assertEquals(200, WireResponder.resolvePullLimit(500, 50, 200));
  }

  @Test
  void parseClientMsgIdPrefersBodyThenNumericWireId() {
    assertEquals(123L, WireResponder.parseClientMsgId(123L, "456"));
    assertEquals(456L, WireResponder.parseClientMsgId(0L, " 456 "));
    assertEquals(0L, WireResponder.parseClientMsgId(0L, "0"));
    assertEquals(0L, WireResponder.parseClientMsgId(0L, "-5"));
    assertEquals(0L, WireResponder.parseClientMsgId(0L, "not-a-number"));
    assertEquals(0L, WireResponder.parseClientMsgId(0L, null));
  }
}
