package com.github.moxib.pomelo.routing;

import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PushCodecBatchTest {

  @Test
  void encodeAndDecodeBatchPreservesPayloadAndTargets() {
    byte[] body = "group-payload".getBytes(StandardCharsets.UTF_8);
    List<PushCodec.Target> targets = List.of(
      new PushCodec.Target("1001", "web"),
      new PushCodec.Target("1002", "ios"),
      new PushCodec.Target("1003", "")
    );
    Buffer buf = PushCodec.encodeBatch(0x32, body, 123456789L, targets);

    assertTrue(PushCodec.isBatch(buf));
    PushCodec.BatchPush decoded = PushCodec.decodeBatch(buf);
    assertEquals(0x32, decoded.cmd());
    assertArrayEquals(body, decoded.body());
    assertEquals(123456789L, decoded.sentAtEpochMs());
    assertEquals(targets, decoded.targets());
  }

  @Test
  void singleEnvelopeIsNotDetectedAsBatch() {
    PushEnvelope env = new PushEnvelope("1001", 0x22, new byte[]{1, 2, 3});
    env.setTargetPlatform("android");
    Buffer buf = PushCodec.encode(env);

    assertFalse(PushCodec.isBatch(buf));
    PushEnvelope decoded = PushCodec.decode(buf);
    assertEquals("1001", decoded.getTargetUserId());
    assertEquals("android", decoded.getTargetPlatform());
  }
}
