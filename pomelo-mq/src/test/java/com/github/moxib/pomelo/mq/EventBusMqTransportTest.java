package com.github.moxib.pomelo.mq;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EventBusMqTransportTest {

  private Vertx vertx;

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (vertx != null) {
      vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void publishesAndConsumesWithTagFilterAndDelay() throws Exception {
    MqTransport transport = new EventBusMqTransport(vertx);
    transport.start().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

    List<MqMessage> received = new CopyOnWriteArrayList<>();
    CountDownLatch latch = new CountDownLatch(2);
    transport.subscribe("pomelo-group-push", "c2g", msg -> {
      received.add(msg);
      latch.countDown();
      return Future.succeededFuture();
    }).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

    byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
    transport.publish(new MqMessage("pomelo-group-push", "c2g", "g1", payload, Map.of("k", "v"), null));
    // 不匹配的 tag 应被过滤
    transport.publish(MqMessage.of("pomelo-group-push", "other", "g2", payload));
    // 轻量延迟消息
    transport.publish(MqMessage.of("pomelo-group-push", "c2g", "g3", payload)
      .withDelay(System.currentTimeMillis() + 50));

    assertTrue(latch.await(5, TimeUnit.SECONDS));
    assertEquals(2, received.size());
    assertEquals("g1", received.get(0).key());
    assertEquals("v", received.get(0).properties().get("k"));
    assertArrayEquals(payload, received.get(0).body());
    assertEquals("g3", received.get(1).key());

    transport.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  @Test
  void factoryFallsBackToEventBusWhenRocketMqEndpointsBlank() {
    MqConfig blank = new MqConfig(
      MqConfig.MqType.ROCKETMQ, "", "t", "g", "", "", "", 3000, 2, 32, 15, 30);
    assertEquals(MqConfig.MqType.EVENTBUS, MqTransportFactory.create(vertx, blank).type());

    MqConfig configured = new MqConfig(
      MqConfig.MqType.ROCKETMQ, "127.0.0.1:8081", "t", "g", "", "", "", 3000, 2, 32, 15, 30);
    assertEquals(MqConfig.MqType.ROCKETMQ, MqTransportFactory.create(vertx, configured).type());
  }
}
