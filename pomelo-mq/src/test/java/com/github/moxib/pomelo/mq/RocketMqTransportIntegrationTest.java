package com.github.moxib.pomelo.mq;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.FixedHostPortGenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RocketMQ 5.x Proxy 真实环境端到端集成测试（收发 / Tag 过滤 / EventLoop 线程 / Ack / 失败重试 / 延迟消息）。
 * <p>
 * 镜像体积较大且启动耗时约 15~30s，默认跳过；需在具备 Docker 环境时显式启用：
 * <pre>
 *   ./mvnw test -pl pomelo-mq -am -Dtest=RocketMqTransportIntegrationTest -Drocketmq.it=true
 * </pre>
 */
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfSystemProperty(named = "rocketmq.it", matches = "true")
@DisplayName("RocketMQ 5.x Proxy 端到端集成测试")
class RocketMqTransportIntegrationTest {

  private static final int PROXY_PORT = findFreePort();
  private static final String NORMAL_TOPIC = "pomelo-it-push";
  private static final String DELAY_TOPIC = "pomelo-it-delay";
  private static final String CONSUMER_GROUP = "pomelo-it-consumer";

  private static final String START_SCRIPT = String.join("\n",
    "set -e",
    "printf 'brokerClusterName=DefaultCluster\\nbrokerName=broker-a\\nbrokerId=0\\nbrokerIP1=127.0.0.1\\nautoCreateTopicEnable=false\\nenableControllerMode=false\\n' > /tmp/broker.conf",
    "printf '{\"rocketMQClusterName\":\"DefaultCluster\",\"grpcServerPort\":%d}' > /tmp/rmq-proxy.json",
    "nohup sh /home/rocketmq/rocketmq-5.3.1/bin/mqnamesrv > /tmp/namesrv.log 2>&1 &",
    "sleep 3",
    "exec sh /home/rocketmq/rocketmq-5.3.1/bin/mqbroker -n 127.0.0.1:9876 --enable-proxy -c /tmp/broker.conf -pc /tmp/rmq-proxy.json"
  ).formatted(PROXY_PORT);

  @SuppressWarnings("deprecation")
  @Container
  static final FixedHostPortGenericContainer<?> ROCKETMQ = new FixedHostPortGenericContainer<>("apache/rocketmq:5.3.1")
    .withFixedExposedPort(PROXY_PORT, PROXY_PORT)
    .withEnv("JAVA_OPT_EXT", "-Xms256m -Xmx512m")
    .withCommand("sh", "-c", START_SCRIPT)
    .waitingFor(Wait.forLogMessage(".*rocketmq-proxy startup successfully.*\\n", 1).withStartupTimeout(Duration.ofSeconds(90)));

  @Test
  @DisplayName("验证普通收发、Tag 过滤、EventLoop 回调、失败重试（未 ack）与延迟消息")
  void endToEndPublishConsumeRetryAndDelay() throws Exception {
    execAdmin("updateTopic -n 127.0.0.1:9876 -b 127.0.0.1:10911 -t " + NORMAL_TOPIC + " -a +message.type=NORMAL");
    execAdmin("updateTopic -n 127.0.0.1:9876 -b 127.0.0.1:10911 -t " + DELAY_TOPIC + " -a +message.type=DELAY");
    execAdmin("updateSubGroup -n 127.0.0.1:9876 -b 127.0.0.1:10911 -g " + CONSUMER_GROUP + " -o true");
    waitForTopicRoute(NORMAL_TOPIC);
    waitForTopicRoute(DELAY_TOPIC);

    Vertx vertx = Vertx.vertx();
    MqConfig config = new MqConfig(
      MqConfig.MqType.ROCKETMQ,
      "127.0.0.1:" + PROXY_PORT,
      NORMAL_TOPIC,
      CONSUMER_GROUP,
      "",
      "",
      "",
      5_000L,
      2,
      16,
      3L,
      10L,
      false
    );
    RocketMqTransport transport = new RocketMqTransport(vertx, config);
    try {
      await(transport.start(), 20);

      CompletableFuture<MqMessage> normalReceived = new CompletableFuture<>();
      AtomicBoolean onEventLoop = new AtomicBoolean(false);
      AtomicBoolean wrongTagSeen = new AtomicBoolean(false);
      AtomicInteger retryAttempts = new AtomicInteger(0);
      CompletableFuture<Void> retrySucceeded = new CompletableFuture<>();

      await(transport.subscribe(NORMAL_TOPIC, "c2g", msg -> {
        Context ctx = Vertx.currentContext();
        if (ctx != null && ctx.isEventLoopContext()) {
          onEventLoop.set(true);
        }
        if ("other".equals(msg.tag())) {
          wrongTagSeen.set(true);
          return Future.succeededFuture();
        }
        String text = new String(msg.body(), StandardCharsets.UTF_8);
        if ("hello-normal".equals(text)) {
          normalReceived.complete(msg);
          return Future.succeededFuture();
        }
        if ("hello-retry".equals(text)) {
          if (retryAttempts.incrementAndGet() == 1) {
            return Future.failedFuture("simulated failure for redelivery");
          }
          retrySucceeded.complete(null);
          return Future.succeededFuture();
        }
        return Future.succeededFuture();
      }), 20);

      // 1. 普通消息 + 非匹配 tag 消息
      await(transport.publish(new MqMessage(
        NORMAL_TOPIC, "other", "k-ignored", "ignored".getBytes(StandardCharsets.UTF_8), Map.of(), null)), 10);
      await(transport.publish(new MqMessage(
        NORMAL_TOPIC, "c2g", "k-1", "hello-normal".getBytes(StandardCharsets.UTF_8), Map.of("traceId", "t-1"), null)), 10);

      MqMessage got = normalReceived.get(20, TimeUnit.SECONDS);
      assertEquals("c2g", got.tag());
      assertEquals("k-1", got.key());
      assertEquals("t-1", got.properties().get("traceId"));
      assertTrue(onEventLoop.get(), "消费回调必须运行在 Vert.x EventLoop 线程");

      // 2. 失败不 ack -> 等待不可见时间到期后重试成功
      await(transport.publish(new MqMessage(
        NORMAL_TOPIC, "c2g", "k-retry", "hello-retry".getBytes(StandardCharsets.UTF_8), Map.of(), null)), 10);
      retrySucceeded.get(30, TimeUnit.SECONDS);
      assertTrue(retryAttempts.get() >= 2, "失败消息未 ack 应被重新投递");
      assertTrue(!wrongTagSeen.get(), "不匹配的 tag 不应被消费");

      // 3. 延迟消息
      CompletableFuture<Long> delayReceivedAt = new CompletableFuture<>();
      await(transport.subscribe(DELAY_TOPIC, "*", msg -> {
        if ("hello-delay".equals(new String(msg.body(), StandardCharsets.UTF_8))) {
          delayReceivedAt.complete(System.currentTimeMillis());
        }
        return Future.succeededFuture();
      }), 20);
      long sentAt = System.currentTimeMillis();
      long targetAt = sentAt + 2_000L;
      await(transport.publish(new MqMessage(
        DELAY_TOPIC, "delay", "k-delay", "hello-delay".getBytes(StandardCharsets.UTF_8), Map.of(), targetAt)), 10);
      long receivedAt = delayReceivedAt.get(20, TimeUnit.SECONDS);
      assertTrue(receivedAt - sentAt >= 1_500L, "延迟消息应在目标投递时间之后到达");
    } finally {
      await(transport.close(), 15);
      vertx.close();
    }
  }

  private static void waitForTopicRoute(String topic) throws Exception {
    for (int i = 0; i < 20; i++) {
      var res = ROCKETMQ.execInContainer("sh", "-c",
        "sh /home/rocketmq/rocketmq-5.3.1/bin/mqadmin topicRoute -n 127.0.0.1:9876 -t " + topic);
      if (res.getExitCode() == 0 && res.getStdout() != null && res.getStdout().contains("broker-a")) {
        return;
      }
      Thread.sleep(500L);
    }
    throw new IllegalStateException("Topic route not ready in namesrv: " + topic);
  }

  private static void execAdmin(String args) throws Exception {
    var result = ROCKETMQ.execInContainer("sh", "-c",
      "sh /home/rocketmq/rocketmq-5.3.1/bin/mqadmin " + args);
    assertEquals(0, result.getExitCode(),
      "mqadmin failed: " + args + "\nstdout=" + result.getStdout() + "\nstderr=" + result.getStderr());
  }

  private static <T> T await(Future<T> future, long timeoutSec) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(timeoutSec, TimeUnit.SECONDS);
  }

  private static int findFreePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new IllegalStateException("无法分配空闲端口", e);
    }
  }
}
