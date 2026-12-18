package com.github.moxib.pomelo.mq;

import io.vertx.core.buffer.Buffer;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * {@link MqMessage} 的轻量二进制编解码（供 EventBus 传输使用）。
 */
final class MqMessageCodec {

  private MqMessageCodec() {}

  static Buffer encode(MqMessage msg) {
    byte[] topic = utf8(msg.topic());
    byte[] tag = utf8(msg.tag());
    byte[] key = utf8(msg.key());
    byte[] body = msg.body() != null ? msg.body() : new byte[0];
    Map<String, String> props = msg.properties() != null ? msg.properties() : Map.of();

    Buffer buf = Buffer.buffer(64 + body.length);
    writeString(buf, topic);
    writeString(buf, tag);
    writeString(buf, key);
    buf.appendInt(body.length);
    if (body.length > 0) {
      buf.appendBytes(body);
    }
    buf.appendInt(props.size());
    for (Map.Entry<String, String> e : props.entrySet()) {
      writeString(buf, utf8(e.getKey()));
      writeString(buf, utf8(e.getValue()));
    }
    buf.appendLong(msg.deliveryTimestampMs() != null ? msg.deliveryTimestampMs() : -1L);
    return buf;
  }

  static MqMessage decode(Buffer buf) {
    int[] pos = new int[]{0};
    String topic = readString(buf, pos);
    String tag = readString(buf, pos);
    String key = readString(buf, pos);
    int bodyLen = buf.getInt(pos[0]);
    pos[0] += 4;
    byte[] body = bodyLen > 0 ? buf.getBytes(pos[0], pos[0] + bodyLen) : new byte[0];
    pos[0] += bodyLen;
    int propCount = buf.getInt(pos[0]);
    pos[0] += 4;
    Map<String, String> props = propCount > 0 ? new HashMap<>(propCount) : Map.of();
    for (int i = 0; i < propCount; i++) {
      String k = readString(buf, pos);
      String v = readString(buf, pos);
      props.put(k, v);
    }
    long delivery = buf.getLong(pos[0]);
    return new MqMessage(topic, tag, key, body, props, delivery >= 0 ? delivery : null);
  }

  private static byte[] utf8(String s) {
    return s != null ? s.getBytes(StandardCharsets.UTF_8) : new byte[0];
  }

  private static void writeString(Buffer buf, byte[] bytes) {
    buf.appendUnsignedShort(bytes.length);
    if (bytes.length > 0) {
      buf.appendBytes(bytes);
    }
  }

  private static String readString(Buffer buf, int[] pos) {
    int len = buf.getUnsignedShort(pos[0]);
    pos[0] += 2;
    String s = len > 0 ? buf.getString(pos[0], pos[0] + len) : "";
    pos[0] += len;
    return s;
  }
}
