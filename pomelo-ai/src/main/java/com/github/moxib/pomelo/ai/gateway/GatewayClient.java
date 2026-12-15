package com.github.moxib.pomelo.ai.gateway;

import com.github.moxib.pomelo.ai.AiBotConfig;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.auth.AuthProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.heartbeat.HeartbeatProto;
import com.github.moxib.pomelo.proto.pull.PullProto;
import com.google.protobuf.Message;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.parsetools.RecordParser;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_AUTH_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PING_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PONG_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_PULL_REQ_VALUE;

/**
 * bot 的网关接入客户端（TCP 形态，帧格式与网关/benchmark 对称：4 字节长度前缀 + ImMessage）。
 * <p>
 * 生命周期：HTTP 登录换 token → TCP 连接 → AUTH（platform=unknown 槽位，不参与互踢）
 * → 离线补拉推进水位 → 30s 心跳（PONG 超时主动断开触发重连）。
 * 断线后指数退避（2s→30s 封顶）整轮重来（token 顺手换新，过期无感）；
 * 重连途中的登录/连接/认证任一步失败都继续退避重试，直到重新上线。
 * 上行业务请求走 request()；推送帧（messageId 为空，如 C2C_NOTIFY）回调 pushListener。
 */
public final class GatewayClient {

  private static final Logger LOG = LoggerFactory.getLogger(GatewayClient.class);

  /** 心跳节奏与判定：30s 一跳，45s 没听到 PONG 视为半开连接 */
  private static final long HEARTBEAT_INTERVAL_MS = 30_000;
  private static final long PONG_TIMEOUT_MS = 45_000;
  /** 离线补拉单页大小与安全页数上限（防异常服务端死循环） */
  private static final int PULL_PAGE_LIMIT = 50;
  private static final int PULL_MAX_PAGES = 200;

  public interface PushListener {
    void onPush(ImMessage frame);
  }

  private final Vertx vertx;
  private final AiBotConfig config;
  private final WebClient http;
  private final NetClient client;
  private final Map<String, CompletableFuture<ImMessage>> pending = new ConcurrentHashMap<>();
  private final AtomicLong lastSeq = new AtomicLong(0);
  private final AtomicBoolean stopped = new AtomicBoolean(false);
  /** 已有定时器在等待重连：断线回调与 start() 失败回调可能先后到达，只保留一条重连链路 */
  private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);

  private volatile PushListener pushListener = f -> {
  };
  private volatile NetSocket socket;
  private volatile long selfId;
  private volatile String authToken = "";
  private volatile long lastPongAt;
  private volatile long heartbeatTimer = -1;
  private int reconnectAttempts;

  public GatewayClient(Vertx vertx, AiBotConfig config) {
    this.vertx = vertx;
    this.config = config;
    // 容器内 pomelo API 是自签 TLS（POMELO_TLS_ENABLED=true）：需显式 apiTrustAll，
    // 同时关掉主机名校验，否则会被 "Missing hostname verification algorithm" 拒掉
    boolean ssl = config.apiBaseUrl().startsWith("https");
    this.http = WebClient.create(vertx, new WebClientOptions()
      .setSsl(ssl)
      .setTrustAll(ssl && config.apiTrustAll())
      .setVerifyHost(!(ssl && config.apiTrustAll()))
      .setFollowRedirects(true));
    this.client = vertx.createNetClient(new NetClientOptions()
      .setSsl(config.gatewayTls())
      // trustAll 只跳过证书链，不跳过主机名校验：容器内用 gateway 主机名连只签给
      // pomelo.host 的证书时必须一并关闭（与 benchmark 客户端同一处理）
      .setTrustAll(config.gatewayTls() && config.gatewayTrustAll())
      .setHostnameVerificationAlgorithm(
        config.gatewayTls() && !config.gatewayTrustAll() ? "HTTPS" : ""));
  }

  public void setPushListener(PushListener listener) {
    this.pushListener = listener;
  }

  /** 登录账号的 Snowflake ID（AUTH 成功后有效） */
  public long selfId() {
    return selfId;
  }

  /** 整轮接入：登录 → 连接 → 认证 → 离线补拉 → 心跳 */
  public Future<Void> start() {
    return login()
      .compose(session -> connectAndAuth(session.token(), session.userId()))
      .compose(v -> {
        reconnectAttempts = 0;
        LOG.info("bot 已上线: userId={} gateway={}:{}(tls={})",
          selfId, config.gatewayHost(), config.gatewayPort(), config.gatewayTls());
        startHeartbeat();
        return pullOffline();
      });
  }

  public void shutdown() {
    stopped.set(true);
    if (heartbeatTimer != -1) {
      vertx.cancelTimer(heartbeatTimer);
      heartbeatTimer = -1;
    }
    failPending("bot 关闭");
    NetSocket s = socket;
    if (s != null) {
      s.close();
    }
    client.close();
  }

  /** 业务请求（RESP 按 messageId 关联回来）；未连接/未认证时直接失败 */
  public Future<ImMessage> request(int cmd, Message body, Map<String, String> headers) {
    NetSocket s = socket;
    if (!stopped.get() && s != null) {
      String messageId = "ai-" + UUID.randomUUID();
      ImMessage frame = ImMessage.builder()
        .magic(ImMessage.MAGIC_NUMBER)
        .version(ImMessage.WIRE_PROTOCOL_VERSION)
        .codecId((byte) 0)
        .cmd(cmd)
        .messageId(messageId)
        .body(body.toByteArray())
        .varHeaders(headers)
        .build();
      CompletableFuture<ImMessage> future = new CompletableFuture<>();
      pending.put(messageId, future);
      s.write(frame.encodeToWire());
      return Future.fromCompletionStage(future);
    }
    return Future.failedFuture("网关未连接");
  }

  // ================================================================
  // 登录与接入
  // ================================================================

  private Future<LoginSession> login() {
    return http.postAbs(config.apiBaseUrl() + "/api/user/login")
      .sendJsonObject(new JsonObject()
        .put("userName", config.botUserName())
        .put("password", config.botPassword()))
      .map(resp -> {
        JsonObject body = resp.bodyAsJsonObject();
        if (resp.statusCode() != 200 || body == null || body.getString("token") == null) {
          throw new IllegalStateException("bot 登录失败: HTTP " + resp.statusCode()
            + " " + (body == null ? "" : body.getString("message", "")));
        }
        return new LoginSession(Long.parseLong(body.getString("userId")), body.getString("token"));
      });
  }

  /** 拉取管理端下发的最新运行时 AI 配置（需先登录换取 token） */
  public Future<JsonObject> fetchRuntimeAiConfig() {
    String token = authToken;
    if (token == null || token.isEmpty()) {
      return Future.failedFuture(new IllegalStateException("bot 尚未登录"));
    }
    return http.getAbs(config.apiBaseUrl() + "/api/ai/runtime-config")
      .putHeader("Authorization", "Bearer " + token)
      .send()
      .map(resp -> {
        if (resp.statusCode() != 200) {
          throw new IllegalStateException("拉取 AI 运行时配置失败: HTTP " + resp.statusCode());
        }
        return resp.bodyAsJsonObject();
      });
  }

  private Future<Void> connectAndAuth(String token, long userId) {
    this.authToken = token;
    selfId = userId;
    return client.connect(config.gatewayPort(), config.gatewayHost())
      .compose(s -> {
        socket = s;
        lastPongAt = System.currentTimeMillis();
        setupParser(s);
        // 旧连接的关闭事件晚到时不能当作当前连接断开
        s.closeHandler(v -> {
          if (socket == s) {
            onDisconnected();
          }
        });
        s.exceptionHandler(e -> LOG.warn("网关连接异常: {}", e.getMessage()));
        AuthProto.AuthReq auth = AuthProto.AuthReq.newBuilder()
          .setToken(token)
          .setDeviceId("pomelo-ai")
          .setPlatform("unknown")
          .setAppVersion("1.0.0")
          .build();
        return request(CMD_AUTH_REQ_VALUE, auth, Map.of())
          .compose(resp -> {
            AuthProto.AuthResp authResp;
            try {
              authResp = AuthProto.AuthResp.parseFrom(resp.getBody());
            } catch (Exception e) {
              return Future.failedFuture(new IllegalStateException("AUTH_RESP 解析失败", e));
            }
            if (authResp.getCode() != 0) {
              // 网关只会在鉴权超时后才关闭未认证连接；这里主动关掉，立刻进入重连
              s.close();
              return Future.failedFuture("认证被拒: " + authResp.getMessage());
            }
            return Future.succeededFuture();
          });
      });
  }

  private void setupParser(NetSocket s) {
    RecordParser parser = RecordParser.newFixed(4);
    int[] size = {-1};
    parser.setOutput(buff -> {
      if (size[0] == -1) {
        size[0] = buff.getInt(0);
        parser.fixedSizeMode(size[0]);
      } else {
        ImMessage msg = new ImMessage();
        msg.readFromWire(buff);
        parser.fixedSizeMode(4);
        size[0] = -1;
        onFrame(msg);
      }
    });
    s.handler(parser);
  }

  private void onFrame(ImMessage msg) {
    // PONG 既可能是无 messageId 的推送，也会作为 PING 的响应带回原 messageId；
    // 必须在 pending 分支之前刷新存活时间，否则心跳永远判超时、反复重连
    if (msg.getCmd() == CMD_PONG_VALUE) {
      lastPongAt = System.currentTimeMillis();
    }
    String messageId = msg.getMessageId();
    if (messageId != null && !messageId.isEmpty()) {
      CompletableFuture<ImMessage> future = pending.remove(messageId);
      if (future != null) {
        future.complete(msg);
        return;
      }
    }
    if (msg.getCmd() == CMD_PONG_VALUE) {
      return;
    }
    // 推送帧（C2C_NOTIFY 等）：messageId 为空，交业务分拣
    pushListener.onPush(msg);
  }

  private void onDisconnected() {
    socket = null;
    // 距上次 PONG 的时间是判断"心跳还活着但连接被对端/中间设备掐断"的关键证据
    LOG.warn("网关连接断开（距上次 PONG {}ms）", System.currentTimeMillis() - lastPongAt);
    failPending("网关连接断开");
    stopHeartbeat();
    scheduleReconnect();
  }

  private void scheduleReconnect() {
    if (stopped.get() || !reconnectScheduled.compareAndSet(false, true)) {
      return;
    }
    int attempt = ++reconnectAttempts;
    long delay = Math.min(30_000L, 1000L << Math.min(attempt, 5));
    LOG.warn("网关断开，{}ms 后第 {} 次重连", delay, attempt);
    vertx.setTimer(delay, t -> {
      reconnectScheduled.set(false);
      if (stopped.get()) {
        return;
      }
      start().onFailure(e -> {
        LOG.error("重连失败: {}", e.getMessage());
        scheduleReconnect();
      });
    });
  }

  // ================================================================
  // 心跳与离线补拉
  // ================================================================

  private void startHeartbeat() {
    stopHeartbeat();
    heartbeatTimer = vertx.setPeriodic(HEARTBEAT_INTERVAL_MS, t -> {
      if (System.currentTimeMillis() - lastPongAt > PONG_TIMEOUT_MS) {
        LOG.warn("PONG 超时（>{}ms），主动断开触发重连", PONG_TIMEOUT_MS);
        NetSocket s = socket;
        if (s != null) {
          s.close();
        }
        return;
      }
      HeartbeatProto.Ping ping = HeartbeatProto.Ping.newBuilder().setClientTime(System.currentTimeMillis()).build();
      request(CMD_PING_VALUE, ping, Map.of());
    });
  }

  private void stopHeartbeat() {
    if (heartbeatTimer != -1) {
      vertx.cancelTimer(heartbeatTimer);
      heartbeatTimer = -1;
    }
  }

  /**
   * 离线补拉：推进收件箱水位。PR1 的流登记不落盘，离线期间的消息没有可用的
   * stream_id（无法流式回复也不补发全文），只推进水位并记日志；补发策略留待后续。
   */
  private Future<Void> pullOffline() {
    return pullPage(0);
  }

  private Future<Void> pullPage(int page) {
    if (page >= PULL_MAX_PAGES) {
      LOG.warn("离线补拉达到页数上限 {}，暂停", PULL_MAX_PAGES);
      return Future.succeededFuture();
    }
    PullProto.PullReq req = PullProto.PullReq.newBuilder()
      .setLimit(PULL_PAGE_LIMIT)
      .setSeq(lastSeq.get())
      .build();
    return request(CMD_PULL_REQ_VALUE, req, Map.of("userId", String.valueOf(selfId)))
      .compose(resp -> {
        PullProto.PullResp pull;
        try {
          pull = PullProto.PullResp.parseFrom(resp.getBody());
        } catch (Exception e) {
          return Future.failedFuture("PULL_RESP 解析失败");
        }
        if (pull.getCode() != 0) {
          return Future.failedFuture("离线补拉失败: " + pull.getMessage());
        }
        for (CommonProto.MessageContent m : pull.getMessagesList()) {
          String seq = m.getExtMap().get("seq");
          if (seq != null) {
            lastSeq.accumulateAndGet(Long.parseLong(seq), Math::max);
          }
        }
        int count = pull.getMessagesCount();
        if (count > 0) {
          LOG.info("离线补拉第 {} 页 {} 条（无 stream_id，不回复，仅推进水位到 {}）",
            page + 1, count, lastSeq.get());
        }
        return pull.getHasMore() ? pullPage(page + 1) : Future.succeededFuture();
      });
  }

  private void failPending(String reason) {
    for (Map.Entry<String, CompletableFuture<ImMessage>> e : pending.entrySet()) {
      e.getValue().completeExceptionally(new IllegalStateException(reason));
    }
    pending.clear();
  }

  private record LoginSession(long userId, String token) {
  }
}
