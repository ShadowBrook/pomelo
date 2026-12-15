package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;

import java.util.HashMap;
import java.util.Map;

/**
 * 线协议 Protobuf 请求解析与响应构建工具（替代继承式 ServiceBase）。
 * 后端已冻结为 Protobuf 单编解码，wire codecId 一律写 0。
 */
public final class WireResponder {

  private static final byte[] EMPTY_BYTES = new byte[0];

  private WireResponder() {}

  public static ImMessage reply(ImMessage request, int cmd, Message body) {
    return ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(cmd)
      .messageId(request.getMessageId())
      .body(body != null ? body.toByteArray() : EMPTY_BYTES)
      .varHeaders(new HashMap<>())
      .build();
  }

  public static ImMessage error(ImMessage request, int responseCmd, ErrorCode error, String detail) {
    String msg = detail != null ? detail : error.getDefaultMessage();
    CommonProto.ErrorBody body = CommonProto.ErrorBody.newBuilder()
      .setCode(error.getCode())
      .setMessage(msg)
      .build();
    return reply(request, responseCmd, body);
  }

  public static <T extends Message> T parseBody(ImMessage message, Parser<T> parser) {
    byte[] raw = message.getBody();
    try {
      return parser.parseFrom(raw != null ? raw : EMPTY_BYTES);
    } catch (InvalidProtocolBufferException e) {
      throw new IllegalArgumentException("Protobuf 请求体解码失败: cmd=0x" + Integer.toHexString(message.getCmd()), e);
    }
  }

  public static String userId(ImMessage message) {
    Map<String, String> headers = message.getVarHeaders();
    return headers != null ? headers.get("userId") : null;
  }

  /**
   * 收敛拉取条数：请求值非正时取服务端默认值，上界一律截到 max。
   */
  public static int resolvePullLimit(int requested, int fallback, int max) {
    int limit = requested > 0 ? requested : fallback;
    return Math.min(limit, max);
  }

  /**
   * 解析幂等键来源：优先 proto body 的 messageId，其次 wire messageId（须为纯数字正数）。
   * 都拿不到有效值返回 0，由调用方用 Snowflake 兜底。
   */
  public static long parseClientMsgId(long bodyMessageId, String wireMessageId) {
    if (bodyMessageId > 0) {
      return bodyMessageId;
    }
    if (wireMessageId == null) {
      return 0;
    }
    try {
      long parsed = Long.parseLong(wireMessageId.trim());
      return parsed > 0 ? parsed : 0;
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}
