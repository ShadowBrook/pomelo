package com.github.moxib.pomelo.gateway.handler;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.moxib.pomelo.codec.ProtobufCodec;
import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.resilience.VertxRateLimiter;
import com.github.moxib.pomelo.runtime.GracefulShutdown;
import com.github.moxib.pomelo.security.JwtTokenParser;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.observability.TraceContext;
import com.github.moxib.pomelo.routing.PushCodec;
import com.github.moxib.pomelo.routing.PushEnvelope;
import com.github.moxib.pomelo.proto.auth.AuthProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.ctrl.CtrlProto;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.DeliveryOptions;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;

/**
 * 消息分发器 — Gateway 侧（EventBus 转发 + 精确路由推送 + 同端型互踢）。
 */
public class MessageDispatcher {

  private static final Logger LOG = LoggerFactory.getLogger(MessageDispatcher.class);

  /** 顶号通知文案（客户端据此登出并回到登录页） */
  static final String KICK_REASON = "账号在其他同类型设备上登录，本会话已下线";

  /** 默认业务转发超时（毫秒） */
  static final long DEFAULT_DISPATCH_TIMEOUT_MS = 5000L;

  private final Vertx vertx;
  private final SessionRegistry sessionRegistry;
  private final SessionRouteTable routeTable;
  private final JwtTokenParser jwtParser;
  private final long heartbeatTimeoutMs;
  private final long dispatchTimeoutMs;
  private final int shutdownBatchSize;
  private final long shutdownMaxJitterMs;
  private final RateLimiterConfig msgRateLimitConfig;
  private final Cache<String, RateLimiter> msgRateLimiters;
  private final List<MessageConsumer<?>> consumers = new ArrayList<>();
  // TCP/WS Verticle 共享同一 Dispatcher 时 stop() 会被调用两次，需幂等
  private final AtomicBoolean stopped = new AtomicBoolean(false);

  public MessageDispatcher(Vertx vertx, SessionRegistry sessionRegistry, long heartbeatTimeoutMs) {
    this(vertx, sessionRegistry, heartbeatTimeoutMs,
      ConfigHolder.getLong("gateway.dispatch.timeoutMs", DEFAULT_DISPATCH_TIMEOUT_MS));
  }

  MessageDispatcher(Vertx vertx, SessionRegistry sessionRegistry, long heartbeatTimeoutMs, long dispatchTimeoutMs) {
    this.vertx = vertx;
    this.sessionRegistry = sessionRegistry;
    this.routeTable = new SessionRouteTable(vertx);
    this.heartbeatTimeoutMs = heartbeatTimeoutMs;
    this.dispatchTimeoutMs = dispatchTimeoutMs > 0 ? dispatchTimeoutMs : DEFAULT_DISPATCH_TIMEOUT_MS;
    this.shutdownBatchSize = Math.max(1, ConfigHolder.getInt("gateway.shutdown.batchSize", 500));
    this.shutdownMaxJitterMs = ConfigHolder.getLong("gateway.shutdown.maxJitterMs", 2_000L);
    int maxMsgsPerSec = ConfigHolder.getInt("gateway.rateLimit.messagesPerSecond", 60);
    if (maxMsgsPerSec > 0) {
      this.msgRateLimitConfig = VertxRateLimiter.nonBlockingConfig(maxMsgsPerSec, Duration.ofSeconds(1));
      this.msgRateLimiters = Caffeine.newBuilder()
        .maximumSize(200_000)
        .expireAfterAccess(Duration.ofMinutes(5))
        .build();
    } else {
      this.msgRateLimitConfig = null;
      this.msgRateLimiters = null;
    }
    // AUTH_REQ token 验签解析（与 logic TokenService 复用同一 JwtTokenParser）
    this.jwtParser = new JwtTokenParser(vertx);
    String nodeId = routeTable.getNodeId();
    if (routeTable.isRoutingAvailable()) {
      // 集群：logic 按路由精确投递到本节点专属地址（广播兜底已移除，不再订阅 gateway.push）
      consumers.add(vertx.eventBus().consumer("gateway.push." + nodeId, msg -> deliverPush(msg.body())));
      // 集群：顶号时旧会话可能在其他节点，经此地址通知对方节点执行本地踢
      consumers.add(vertx.eventBus().<JsonObject>consumer("gateway.kick." + nodeId, msg -> {
        JsonObject kick = msg.body();
        SessionRegistry.Session old =
          sessionRegistry.getSession(kick.getString("userId"), kick.getString("platform"));
        if (old != null) {
          LOG.info("跨节点踢下线: userId={} platform={}", old.getUserId(), old.getPlatform());
          kickLocal(old, kick.getString("reason", KICK_REASON));
        }
      }));
      LOG.info("Push/kick consumer registered: gateway.push.{}, gateway.kick.{}", nodeId, nodeId);
    } else {
      // 单进程：logic 经本地 EventBus 点对点投递到本地址
      consumers.add(vertx.eventBus().consumer("gateway.push", msg -> deliverPush(msg.body())));
      LOG.info("Push consumer registered: gateway.push (standalone)");
    }
  }

  /**
   * 节点下线：注销 EventBus 消费者、清理本节点注册的 session 路由，
   * 并在优雅停机摘流阶段对存量连接按批次随机抖动断开，避免大规模重启触发重连风暴。
   */
  public Future<Void> stop() {
    long jitterMs = GracefulShutdown.isDraining() ? shutdownMaxJitterMs : 0L;
    return stop(jitterMs);
  }

  Future<Void> stop(long maxJitterMs) {
    if (!stopped.compareAndSet(false, true)) {
      return Future.succeededFuture();
    }
    List<Future<?>> tasks = new ArrayList<>();
    for (MessageConsumer<?> consumer : consumers) {
      tasks.add(consumer.unregister());
    }
    List<SessionRegistry.Session> online = new ArrayList<>(sessionRegistry.getOnlineSessions());
    for (SessionRegistry.Session session : online) {
      routeTable.unregister(session.getUserId(), session.getPlatform());
    }
    if (!online.isEmpty() && maxJitterMs > 0) {
      LOG.info("优雅停机：开始分批断开 {} 条存量连接（batchSize={}, maxJitterMs={}）",
        online.size(), shutdownBatchSize, maxJitterMs);
      for (int i = 0; i < online.size(); i += shutdownBatchSize) {
        List<SessionRegistry.Session> batch = online.subList(i, Math.min(online.size(), i + shutdownBatchSize));
        long delayMs = ThreadLocalRandom.current().nextLong(1L, maxJitterMs + 1L);
        Promise<Void> batchDone = Promise.promise();
        tasks.add(batchDone.future());
        vertx.setTimer(delayMs, id -> {
          for (SessionRegistry.Session s : batch) {
            s.connection.close();
          }
          batchDone.complete();
        });
      }
    }
    return Future.all(tasks).mapEmpty();
  }

  /** 构造 PONG 响应（心跳由 gateway 本地应答） */
  private ImMessage buildPong(ImMessage request) {
    return ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CMD_PONG_VALUE)
      .messageId(request.getMessageId())
      .build();
  }

  /** 解析 push 并投递给本地连接的用户（支持单帧与同节点批量聚合帧） */
  private void deliverPush(Object msgBody) {
    if (!(msgBody instanceof Buffer buf)) {
      LOG.warn("Unknown push body type: {}", msgBody.getClass().getName());
      return;
    }
    if (PushCodec.isBatch(buf)) {
      PushCodec.BatchPush batch = PushCodec.decodeBatch(buf);
      deliverBatch(batch);
      return;
    }
    PushEnvelope env = PushCodec.decode(buf);
    deliverToConnection(env);
  }

  private void deliverBatch(PushCodec.BatchPush batch) {
    if (batch.targets().isEmpty()) {
      return;
    }
    long sentAt = batch.sentAtEpochMs();
    if (sentAt > 0) {
      PomeloMetrics.histogramTimer("im.push.e2e.latency")
        .record(System.currentTimeMillis() - sentAt, TimeUnit.MILLISECONDS);
    }
    // 批量帧共享同一份线协议编码字节，避免对每个目标重复 encodeToWire
    Buffer wire = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(batch.cmd())
      .messageId("")
      .body(batch.body())
      .build()
      .encodeToWire();
    for (PushCodec.Target target : batch.targets()) {
      if (target.userId() == null) {
        continue;
      }
      String platform = target.platform();
      if (platform == null || platform.isEmpty()) {
        for (SessionRegistry.Session session : sessionRegistry.getSessionsByUserId(target.userId())) {
          session.connection.write(wire);
        }
      } else {
        SessionRegistry.Session session = sessionRegistry.getSession(target.userId(), platform);
        if (session != null) {
          session.connection.write(wire);
        }
      }
    }
  }

  private void deliverToConnection(PushEnvelope env) {
    // push target 统一使用 NanoID (userId)
    String userId = env.getTargetUserId();
    String platform = env.getTargetPlatform();
    if (platform == null || platform.isEmpty()) {
      // 不区分端型：投递给该用户在本节点的全部端会话
      for (SessionRegistry.Session session : sessionRegistry.getSessionsByUserId(userId)) {
        writePush(session, env);
      }
      return;
    }
    SessionRegistry.Session session = sessionRegistry.getSession(userId, platform);
    if (session != null) {
      writePush(session, env);
    }
  }

  private void writePush(SessionRegistry.Session session, PushEnvelope env) {
    // e2e 投递延迟（服务端落库 → gateway 写入连接）；sentAt=0 为旧格式信封，跳过
    long sentAt = env.getSentAtEpochMs();
    if (sentAt > 0) {
      PomeloMetrics.histogramTimer("im.push.e2e.latency")
        .record(System.currentTimeMillis() - sentAt, TimeUnit.MILLISECONDS);
    }
    ImMessage imMsg = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(env.getCmd())
      .messageId(env.getCorrelationMsgId() != null ? env.getCorrelationMsgId() : "")
      .body(env.getBody())
      .build();
    session.connection.write(imMsg.encodeToWire());
  }

  /**
   * 断连清理：注销会话并条件删除其端型路由。
   * TCP/WS Verticle 的 closeHandler/exceptionHandler 统一走这里。
   */
  public void onConnectionClosed(Connection connection) {
    SessionRegistry.Session session = sessionRegistry.unregisterByConnection(connection);
    if (session != null) {
      routeTable.unregister(session.getUserId(), session.getPlatform());
    }
  }

  public void dispatch(Connection connection, ImMessage message) {
    // 身份只取本节点 SessionRegistry 的认证结果；客户端携带的同名 varHeader 一律不可信
    SessionRegistry.Session session = sessionRegistry.getSessionByConnection(connection);
    int cmd = message.getCmd();

    if (session != null) {
      // 任何消息都证明用户在线，重置心跳定时器（以会话身份为准）
      sessionRegistry.resetHeartbeatTimer(session, heartbeatTimeoutMs);
      normalizeSenderHeaders(message, session);
    } else if (cmd != CMD_PING_VALUE && cmd != CMD_AUTH_REQ_VALUE) {
      // 未认证连接仅放行心跳与认证，防止伪造 varHeader 调用业务命令
      LOG.warn("未认证连接请求业务命令，已拒绝: cmd=0x{} remote={}",
        Integer.toHexString(cmd), connection.remoteAddress());
      sendErrorToClient(connection, message, ErrorCode.UNAUTHORIZED, "请先完成认证");
      return;
    }

    // 心跳由 gateway 本地应答
    if (cmd == CMD_PING_VALUE) {
      connection.write(buildPong(message).encodeToWire());
      return;
    }

    // 单用户 / 单 IP 上行消息速率限制（心跳豁免）
    if (msgRateLimiters != null) {
      String limitKey = session != null
        ? "u:" + session.getUserId()
        : "ip:" + (connection.remoteAddress() != null ? connection.remoteAddress().hostAddress() : "unknown");
      RateLimiter limiter = msgRateLimiters.get(limitKey, k -> RateLimiter.of("gw:" + k, msgRateLimitConfig));
      if (!limiter.acquirePermission()) {
        PomeloMetrics.counter("im.gateway.message.rate_limited.total").increment();
        LOG.warn("上行消息触发限流: key={} cmd=0x{}", limitKey, Integer.toHexString(cmd));
        sendErrorToClient(connection, message, ErrorCode.RATE_LIMITED, ErrorCode.RATE_LIMITED.getDefaultMessage());
        return;
      }
    }

    String address = cmdToAddress(cmd);
    if (address == null) {
      handleUnknownCmd(connection, message);
      return;
    }
    String userId = session != null ? session.getUserId() : null;
    String messageId = message.getMessageId();
    Map<String, String> varHeaders = message.getVarHeaders();
    String incomingTrace = varHeaders != null ? varHeaders.get(TraceContext.KEY_TRACE_ID) : null;
    String traceId = (incomingTrace != null && !incomingTrace.isBlank())
      ? incomingTrace
      : (TraceContext.currentOtelTraceId() != null ? TraceContext.currentOtelTraceId() : TraceContext.newTraceId());

    // TCP/WS 同连接多帧共享同一个 Vert.x Context，切入独立 duplicated context 防止并发请求互相覆盖日志上下文
    TraceContext.runInIsolatedContext(traceId, userId, messageId, () -> {
      Buffer wire = message.encodeToWire();
      DeliveryOptions options = new DeliveryOptions().setSendTimeout(dispatchTimeoutMs);
      MultiMap ebHeaders = MultiMap.caseInsensitiveMultiMap();
      TraceContext.inject(ebHeaders, traceId, userId, messageId);
      options.setHeaders(ebHeaders);
      LOG.debug("转发消息到逻辑层: address={} cmd=0x{}", address, Integer.toHexString(cmd));

      vertx.eventBus().<Buffer>request(address, wire, options)
        .onSuccess(replyMsg -> {
          Buffer respBuf = replyMsg.body();
          ImMessage response = new ImMessage();
          response.readFromWire(respBuf.getBuffer(4, respBuf.length()));
          handleSessionUpdates(connection, message, response)
            .onSuccess(proceed -> {
              if (proceed) {
                connection.write(respBuf);
              }
            })
            .onFailure(cause -> {
              LOG.warn("会话状态更新失败，拒绝认证响应: cause={}", cause.getMessage());
              sendErrorToClient(connection, message, ErrorCode.UNAUTHORIZED, "认证凭证无效");
              connection.close();
            });
        })
        .onFailure(cause -> {
          PomeloMetrics.counter("im.gateway.dispatch.fail.total", "address", address).increment();
          LOG.warn("EventBus request failed: address={} cause={}", address, cause.getMessage());
          sendErrorToClient(connection, message, ErrorCode.INTERNAL_ERROR, "服务请求失败或超时");
        });
    });
  }

  /**
   * 以认证会话为准覆写发送者身份头（userId/userName/nickname），
   * 使 logic 层从 varHeader 取到的身份永远可信。
   * peerId、token 等其余头保留（属于请求参数或客户端自身凭证）。
   * 重建头 Map 而非原地修改，避免依赖解码产物可变。
   */
  private void normalizeSenderHeaders(ImMessage message, SessionRegistry.Session session) {
    Map<String, String> normalized = new HashMap<>();
    Map<String, String> headers = message.getVarHeaders();
    if (headers != null) {
      normalized.putAll(headers);
    }
    normalized.put("userId", session.getUserId());
    if (session.userName != null) {
      normalized.put("userName", session.userName);
    }
    if (session.nickname != null) {
      normalized.put("nickname", session.nickname);
    }
    message.setVarHeaders(normalized);
  }

  /**
   * 处理 auth/logout 响应对应的 session 变更。
   * 登录成功时先完成 AUTH_REQ token 验签与本地 SessionRegistry 注册，再允许向客户端写回 AUTH_RESP，
   * 确保客户端收到认证成功响应后立即发出的首条业务请求不会因会话未就绪被拒；
   * 若网关侧验签失败则直接拒绝并关闭连接，杜绝"已收成功响应却未注册会话"的半认证连接。
   */
  private Future<Boolean> handleSessionUpdates(Connection connection, ImMessage request, ImMessage response) {
    if (response.getCmd() == CMD_AUTH_RESP_VALUE) {
      if (isAuthSuccess(response)) {
        return registerSessionFromToken(connection, request);
      }
      return Future.succeededFuture(true);
    }
    if (response.getCmd() == CMD_LOGOUT_RESP_VALUE) {
      // 以连接的认证身份注销，不信任请求中携带的 userId
      SessionRegistry.Session session = sessionRegistry.unregisterByConnection(connection);
      if (session != null) {
        routeTable.unregister(session.getUserId(), session.getPlatform());
        LOG.info("Session 已注销: userId={} platform={}", session.getUserId(), session.getPlatform());
      }
    }
    return Future.succeededFuture(true);
  }

  /** AUTH_REQ 的 token 验签 + 注册 session + 同端型顶号踢下线 */
  private Future<Boolean> registerSessionFromToken(Connection connection, ImMessage request) {
    AuthProto.AuthReq auth = decodeAuthReq(request);
    if (auth == null || auth.getToken() == null || auth.getToken().isEmpty()) {
      sendErrorToClient(connection, request, ErrorCode.UNAUTHORIZED, "缺少认证令牌");
      connection.close();
      return Future.succeededFuture(false);
    }
    String platform = SessionRouteTable.normalizePlatform(auth.getPlatform());
    return jwtParser.validate(auth.getToken())
      .map(claims -> {
        if (claims == null) {
          LOG.warn("Token 无效，拒绝注册 session 并断开连接");
          sendErrorToClient(connection, request, ErrorCode.UNAUTHORIZED, "认证令牌无效");
          connection.close();
          return false;
        }
        long id = claims.getLong("id", 0L);
        // 优先使用 numeric id claim（Snowflake），兼容旧 token 中 sub 为 NanoID 的情况
        String userId = id != 0 ? String.valueOf(id) : claims.getString("sub");
        if (userId == null || userId.isEmpty()) {
          LOG.warn("Token 缺少 userId/id 声明，拒绝注册 session");
          sendErrorToClient(connection, request, ErrorCode.UNAUTHORIZED, "认证令牌缺少用户标识");
          connection.close();
          return false;
        }
        String userName = claims.getString("userName", "");
        String nickname = claims.getString("nickname", "");
        // 同端型槽位注册；被顶掉的旧会话先通知后断连（客户端据此登出而非重连）
        SessionRegistry.Session old =
          sessionRegistry.register(userId, platform, id, connection, userName, nickname, null);
        if (old != null && old.connection != connection) {
          LOG.info("顶号踢下线: userId={} platform={} remote={}",
            userId, platform, old.connection.remoteAddress());
          kickLocal(old, KICK_REASON);
        }
        // 跨节点顶号：必须在该端型路由被本节点覆盖前解析出旧节点
        routeTable.resolve(userId, platform)
          .compose(oldNode -> {
            if (oldNode != null && !oldNode.equals(routeTable.getNodeId())) {
              kickRemote(oldNode, userId, platform, KICK_REASON);
            }
            return routeTable.register(userId, platform);
          });
        sessionRegistry.startHeartbeatTimer(
          sessionRegistry.getSession(userId, platform), heartbeatTimeoutMs);
        LOG.info("Session 已注册: userId={} id={} platform={}", userId, id, platform);
        return true;
      });
  }

  /**
   * 本地踢下线：先投递 KICK_OFFLINE 通知，写完成后再断连，
   * 保证客户端先收到原因（据此登出回登录页）而非当作普通断线重连。
   */
  void kickLocal(SessionRegistry.Session old, String reason) {
    byte[] body = CtrlProto.CtrlNotify.newBuilder()
      .setCtrlType(CtrlProto.CtrlType.CTRL_TYPE_KICK_OFFLINE)
      .setReason(reason)
      .build().toByteArray();
    ImMessage notify = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CMD_CTRL_NOTIFY_VALUE)
      .body(body)
      .build();
    old.connection.write(notify.encodeToWire())
      .onComplete(v -> old.connection.close());
  }

  /** 跨节点踢下线：通知旧路由所在节点执行本地踢（覆盖路由前发出） */
  private void kickRemote(String nodeId, String userId, String platform, String reason) {
    JsonObject kick = new JsonObject()
      .put("userId", userId)
      .put("platform", platform)
      .put("reason", reason);
    vertx.eventBus().send("gateway.kick." + nodeId, kick);
  }

  /** 判断 AUTH_RESP 是否成功（code == 0），body 一律按 Protobuf 解析 */
  private boolean isAuthSuccess(ImMessage response) {
    byte[] body = response.getBody();
    if (body == null || body.length == 0) {
      return false;
    }
    try {
      return ((AuthProto.AuthResp) ProtobufCodec.getCodec(CMD_AUTH_RESP_VALUE).decode(body)).getCode() == 0;
    } catch (Exception e) {
      LOG.warn("AUTH_RESP 解析失败: {}", e.getMessage());
      return false;
    }
  }

  /** 解析 AUTH_REQ 请求体（token + platform），失败返回 null */
  private AuthProto.AuthReq decodeAuthReq(ImMessage request) {
    byte[] body = request.getBody();
    if (body == null || body.length == 0) {
      return null;
    }
    try {
      return (AuthProto.AuthReq) ProtobufCodec.getCodec(CMD_AUTH_REQ_VALUE).decode(body);
    } catch (Exception e) {
      LOG.warn("AUTH_REQ 解析失败: {}", e.getMessage());
      return null;
    }
  }

  private static String cmdToAddress(int cmd) {
    if (cmd == CMD_C2C_REQ_VALUE)          return "logic.c2c";
    if (cmd == CMD_C2G_REQ_VALUE)          return "logic.c2g";
    if (cmd == CMD_GROUP_PULL_MSG_REQ_VALUE)  return "logic.gpull";
    if (cmd == CMD_GROUP_ACK_REQ_VALUE)       return "logic.gack";
    if (cmd == CMD_GROUP_CREATE_REQ_VALUE
      || cmd == CMD_GROUP_INVITE_REQ_VALUE
      || cmd == CMD_GROUP_KICK_REQ_VALUE
      || cmd == CMD_GROUP_TRANSFER_REQ_VALUE
      || cmd == CMD_GROUP_DISSOLVE_REQ_VALUE
      || cmd == CMD_GROUP_UPDATE_REQ_VALUE
      || cmd == CMD_GROUP_GET_INFO_REQ_VALUE
      || cmd == CMD_GROUP_GET_MEMBERS_REQ_VALUE
      || cmd == CMD_GROUP_GET_MY_GROUPS_REQ_VALUE
      || cmd == CMD_GROUP_MSG_READ_REQ_VALUE
      || cmd == CMD_GROUP_READ_STATE_REQ_VALUE) {
      return "logic.group";
    }
    if (cmd == CMD_AUTH_REQ_VALUE)         return "logic.auth";
    if (cmd == CMD_LOGOUT_REQ_VALUE)       return "logic.auth";
    if (cmd == CMD_CTRL_REQ_VALUE)         return "logic.ctrl";
    if (cmd == CMD_ACK_REQ_VALUE)          return "logic.ack";
    if (cmd == CMD_UPLOAD_REQ_VALUE)       return "logic.upload";
    if (cmd == CMD_PROFILE_UPDATE_REQ_VALUE) return "logic.profile";
    if (cmd == CMD_PULL_REQ_VALUE)         return "logic.pull";
    // 音视频通话（0xB0~0xB8 段；群命令 0x0070~0x009D 的硬编码区间勿复用）
    if (cmd >= CMD_CALL_INVITE_REQ_VALUE && cmd <= CMD_CALL_TOKEN_REQ_VALUE) return "logic.call";
    // LLM 流式回复（bot 上行分片；CMD_STREAM_NOTIFY 是 S→C 推送，客户端不会上行）
    if (cmd == CMD_STREAM_PUBLISH_REQ_VALUE) return "logic.stream";
    if (cmd == CMD_FRIEND_SEARCH_REQ_VALUE) return "logic.friend";
    if (cmd == CMD_FRIEND_ADD_REQ_VALUE)    return "logic.friend";
    if (cmd == CMD_FRIEND_ACCEPT_REQ_VALUE) return "logic.friend";
    if (cmd == CMD_FRIEND_DELETE_REQ_VALUE) return "logic.friend";
    return null;
  }

  private void handleUnknownCmd(Connection connection, ImMessage request) {
    String msg = "Unknown cmd: 0x" + Integer.toHexString(request.getCmd());
    byte[] body = CommonProto.ErrorBody.newBuilder()
      .setCode(ErrorCode.UNKNOWN_CMD.getCode()).setMessage(msg).build().toByteArray();
    ImMessage response = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER).version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0).cmd(CMD_ERROR_VALUE).messageId(request.getMessageId()).body(body)
      .build();
    connection.write(response.encodeToWire());
  }

  private void sendErrorToClient(Connection connection, ImMessage request, ErrorCode errorCode, String detail) {
    String msg = detail != null ? detail : errorCode.getDefaultMessage();
    byte[] body = CommonProto.ErrorBody.newBuilder()
      .setCode(errorCode.getCode()).setMessage(msg).build().toByteArray();
    ImMessage response = ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER).version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0).cmd(CMD_ERROR_VALUE).messageId(request.getMessageId()).body(body)
      .build();
    connection.write(response.encodeToWire());
  }

  public SessionRegistry getSessionRegistry() {
    return sessionRegistry;
  }

  public SessionRouteTable getRouteTable() {
    return routeTable;
  }
}
