package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.mq.MqConfig;
import com.github.moxib.pomelo.mq.MqMessage;
import com.github.moxib.pomelo.mq.MqTransport;
import com.github.moxib.pomelo.routing.PushCodec;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PushRouterBatchTest {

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
  void aggregatesMultipleTargetsOnSameGatewayIntoSingleBatchFrame() throws Exception {
    Map<String, Map<String, String>> table = Map.of(
      "u1", Map.of("web", "gw-a", "ios", "gw-a"),
      "u2", Map.of("android", "gw-a"),
      "u3", Map.of("web", "gw-b"),
      "u4", Map.of("web", "gw-dead")
    );
    List<String> unregistered = new CopyOnWriteArrayList<>();
    SessionRouteTable fake = new SessionRouteTable(vertx) {
      @Override
      public boolean isRoutingAvailable() {
        return true;
      }

      @Override
      public Future<Map<String, String>> resolveAll(String userId) {
        return Future.succeededFuture(table.getOrDefault(userId, Map.of()));
      }

      @Override
      public Future<Boolean> isNodeAlive(String nodeId) {
        return Future.succeededFuture(!"gw-dead".equals(nodeId));
      }

      @Override
      public Future<Void> unregister(String userId, String platform, String expectedNodeId) {
        unregistered.add(userId + ":" + platform + "@" + expectedNodeId);
        return Future.succeededFuture();
      }
    };

    List<Buffer> gwAMsgs = new CopyOnWriteArrayList<>();
    List<Buffer> gwBMsgs = new CopyOnWriteArrayList<>();
    CountDownLatch latch = new CountDownLatch(2);
    vertx.eventBus().<Buffer>consumer("gateway.push.gw-a", m -> {
      gwAMsgs.add(m.body());
      latch.countDown();
    });
    vertx.eventBus().<Buffer>consumer("gateway.push.gw-b", m -> {
      gwBMsgs.add(m.body());
      latch.countDown();
    });

    PushRouter router = new PushRouter(vertx, fake);
    router.pushBatch(List.of("u1", "u2", "u3", "u4", "u5-offline"), 0x32, new byte[]{7, 8});

    assertTrue(latch.await(5, TimeUnit.SECONDS));
    assertEquals(1, gwAMsgs.size());
    assertTrue(PushCodec.isBatch(gwAMsgs.get(0)));
    PushCodec.BatchPush batchA = PushCodec.decodeBatch(gwAMsgs.get(0));
    assertEquals(0x32, batchA.cmd());
    assertEquals(Set.of(
      new PushCodec.Target("u1", "web"),
      new PushCodec.Target("u1", "ios"),
      new PushCodec.Target("u2", "android")
    ), Set.copyOf(batchA.targets()));

    assertEquals(1, gwBMsgs.size());
    assertFalse(PushCodec.isBatch(gwBMsgs.get(0)));
    PushEnvelope singleB = PushCodec.decode(gwBMsgs.get(0));
    assertEquals("u3", singleB.getTargetUserId());
    assertEquals("web", singleB.getTargetPlatform());

    assertEquals(List.of("u4:web@gw-dead"), unregistered);
  }

  @Test
  void routesBatchThroughRocketMqAndFallsBackOnFailure() throws Exception {
    List<MqMessage> published = new CopyOnWriteArrayList<>();
    AtomicBoolean shouldFail = new AtomicBoolean(false);
    MqTransport fakeMq = new MqTransport() {
      @Override
      public MqConfig.MqType type() {
        return MqConfig.MqType.ROCKETMQ;
      }

      @Override
      public Future<Void> start() {
        return Future.succeededFuture();
      }

      @Override
      public Future<Void> publish(MqMessage message) {
        if (shouldFail.get()) {
          return Future.failedFuture("broker unavailable");
        }
        published.add(message);
        return Future.succeededFuture();
      }

      @Override
      public Future<Void> subscribe(String topic, String tag, Function<MqMessage, Future<Void>> handler) {
        return Future.succeededFuture();
      }

      @Override
      public Future<Void> close() {
        return Future.succeededFuture();
      }
    };

    List<PushEnvelope> directReceived = new CopyOnWriteArrayList<>();
    CountDownLatch fallbackLatch = new CountDownLatch(2);
    PushRouter router = new PushRouter(vertx, new SessionRouteTable(vertx), fakeMq, "pomelo-group-push") {
      @Override
      public void push(PushEnvelope env) {
        directReceived.add(env);
        fallbackLatch.countDown();
      }
    };

    // 正常入队 RocketMQ，不走直推
    router.pushBatch(List.of("u1", "u2"), 0x32, new byte[]{9});
    assertEquals(1, published.size());
    assertEquals("pomelo-group-push", published.get(0).topic());
    assertEquals("c2g", published.get(0).tag());
    assertEquals(0, directReceived.size());

    // 入队失败自动降级直推
    shouldFail.set(true);
    router.pushBatch(List.of("u1", "u2"), 0x32, new byte[]{9});
    assertTrue(fallbackLatch.await(5, TimeUnit.SECONDS));
    assertEquals(2, directReceived.size());
  }
}
