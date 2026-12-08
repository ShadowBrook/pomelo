package com.github.moxib.pomelo.ai.gateway;

import com.github.moxib.pomelo.ai.AiBotConfig;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.auth.AuthProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.heartbeat.HeartbeatProto;
import com.github.moxib.pomelo.proto.pull.PullProto;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.parsetools.RecordParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_AUTH_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_AUTH_RESP_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PING_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PULL_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PULL_RESP_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PONG_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * bot 与网关断开后的恢复：重连是一个持续到成功为止的过程，
 * 任何一步（登录、连接、认证）失败都不能让它停下来。
 */
@DisplayName("GatewayClient 断线重连")
class GatewayClientReconnectTest {

  private static final long AWAIT_MS = 15_000;

  private Vertx vertx;
  private HttpServer loginServer;
  private NetServer gatewayServer;
  private final AtomicInteger loginCalls = new AtomicInteger();
  /** 大于 0 时，接下来的登录请求失败并递减 */
  private final AtomicInteger loginFailures = new AtomicInteger();
  private final AtomicInteger connections = new AtomicInteger();
  /** 拒绝认证的连接序号（从 1 起），-1 表示不拒绝 */
  private volatile int rejectAuthOnConnection = -1;
  /** 离线补拉应答后断开的连接序号（从 1 起，模拟上线即掉线），-1 表示不断开 */
  private volatile int dropAfterPullOnConnection = -1;

  @BeforeEach
  void setUp() throws Exception {
    vertx = Vertx.vertx();
    loginServer = vertx.createHttpServer()
      .requestHandler(req -> {
        if (loginFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
          req.response().setStatusCode(503).end();
          return;
        }
        loginCalls.incrementAndGet();
        req.response().end(new JsonObject().put("userId", "200").put("token", "bot-token").encode());
      })
      .listen(0).toCompletionStage().toCompletableFuture().get(AWAIT_MS, TimeUnit.MILLISECONDS);
    gatewayServer = vertx.createNetServer()
      .connectHandler(this::serve)
      .listen(0).toCompletionStage().toCompletableFuture().get(AWAIT_MS, TimeUnit.MILLISECONDS);
  }

  @AfterEach
  void tearDown() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    vertx.close().onComplete(ar -> latch.countDown());
    assertTrue(latch.await(AWAIT_MS, TimeUnit.MILLISECONDS), "Vertx 应关闭");
  }

  private void serve(NetSocket socket) {
    int seq = connections.incrementAndGet();
    RecordParser parser = RecordParser.newFixed(4);
    int[] size = {-1};
    parser.setOutput(buff -> {
      if (size[0] == -1) {
        size[0] = buff.getInt(0);
        parser.fixedSizeMode(size[0]);
        return;
      }
      parser.fixedSizeMode(4);
      size[0] = -1;
      ImMessage req = new ImMessage();
      req.readFromWire(buff);
      reply(socket, seq, req);
    });
    socket.handler(parser);
  }

  private void reply(NetSocket socket, int connection, ImMessage req) {
    int respCmd;
    byte[] body;
    boolean drop = false;
    switch (req.getCmd()) {
      case CMD_AUTH_REQ_VALUE -> {
        respCmd = CMD_AUTH_RESP_VALUE;
        boolean ok = connection != rejectAuthOnConnection;
        body = AuthProto.AuthResp.newBuilder()
          .setCode(ok ? 0 : 1001)
          .setMessage(ok ? "ok" : "token 无效")
          .build().toByteArray();
      }
      case CMD_PULL_REQ_VALUE -> {
        respCmd = CMD_PULL_RESP_VALUE;
        body = PullProto.PullResp.newBuilder().setCode(0).setMessage("success").build().toByteArray();
        drop = connection == dropAfterPullOnConnection;
      }
      case CMD_PING_VALUE -> {
        respCmd = CMD_PONG_VALUE;
        body = HeartbeatProto.Pong.newBuilder().setClientTime(System.currentTimeMillis()).build().toByteArray();
      }
      default -> {
        return;
      }
    }
    Buffer frame = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(respCmd)
      .messageId(req.getMessageId())
      .body(body)
      .build().encodeToWire();
    // 应答写完再断开，避免把这一帧截断
    Future<Void> written = socket.write(frame);
    if (drop) {
      written.onComplete(v -> socket.close());
    }
  }

  private GatewayClient client() {
    String api = "http://127.0.0.1:" + loginServer.actualPort();
    AiBotConfig config = new AiBotConfig(api, "127.0.0.1", gatewayServer.actualPort(), false,
      "bot", "pw", "echo", "", "", "m", "你是助手", 1024, "2023-06-01", 150, 8, 6, false, false);
    return new GatewayClient(vertx, config);
  }

  private static void await(String what, BooleanSupplier cond) throws InterruptedException {
    long deadline = System.currentTimeMillis() + AWAIT_MS;
    while (!cond.getAsBoolean()) {
      if (System.currentTimeMillis() >= deadline) {
        fail("等待超时: " + what);
      }
      Thread.sleep(50);
    }
  }

  @Test
  @DisplayName("断线重连时登录接口暂时不可用：继续退避重试，直到重新上线")
  void keepsRetryingWhenLoginFailsDuringReconnect() throws Exception {
    dropAfterPullOnConnection = 1;
    GatewayClient client = client();
    try {
      client.start().toCompletionStage().toCompletableFuture().get(AWAIT_MS, TimeUnit.MILLISECONDS);
      loginFailures.set(1);

      await("登录失败一次后仍重新连上网关", () -> connections.get() >= 2);
      assertEquals(2, loginCalls.get(), "首次登录 + 登录失败一次后的重试");
    } finally {
      client.shutdown();
    }
  }

  @Test
  @DisplayName("认证被网关拒绝：立即关闭该连接并重连，且只保留一条重连链路")
  void closesSocketAndReconnectsWhenAuthRejected() throws Exception {
    rejectAuthOnConnection = 1;
    GatewayClient client = client();
    try {
      client.start().toCompletionStage().toCompletableFuture()
        .handle((v, e) -> e)
        .get(AWAIT_MS, TimeUnit.MILLISECONDS);

      await("认证被拒后重新连上网关", () -> connections.get() >= 2);
      // 再等一个重连周期：不应出现第二条重连链路反复登录
      Thread.sleep(2500);
      assertEquals(2, connections.get(), "同一时刻只能有一条重连链路");
      assertEquals(2, loginCalls.get());
    } finally {
      client.shutdown();
    }
  }
}
