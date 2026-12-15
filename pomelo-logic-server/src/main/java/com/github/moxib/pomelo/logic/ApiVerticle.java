package com.github.moxib.pomelo.logic;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.config.JwtTokenParser;
import com.github.moxib.pomelo.config.SessionRouteTable;
import com.github.moxib.pomelo.config.TlsConfig;
import com.github.moxib.pomelo.logic.http.AdminHttpHandler;
import com.github.moxib.pomelo.logic.http.AuthHttpHandler;
import com.github.moxib.pomelo.logic.http.FriendHttpHandler;
import com.github.moxib.pomelo.logic.http.HttpApiSupport;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.infrastructure.MinioObjectPresigner;
import com.github.moxib.pomelo.logic.infrastructure.PgFriendRepository;
import com.github.moxib.pomelo.logic.infrastructure.PgPoolFactory;
import com.github.moxib.pomelo.logic.infrastructure.PgSystemConfigRepository;
import com.github.moxib.pomelo.logic.infrastructure.PgUserRepository;
import com.github.moxib.pomelo.logic.infrastructure.RedisFactory;
import com.github.moxib.pomelo.logic.infrastructure.ReloadableObjectPresigner;
import com.github.moxib.pomelo.logic.service.DynamicConfigService;
import com.github.moxib.pomelo.logic.service.MailService;
import com.github.moxib.pomelo.logic.service.MediaUrlSigner;
import com.github.moxib.pomelo.logic.service.MinioMediaUrlSigner;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.sqlclient.Pool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.function.Function;

/**
 * HTTP API Verticle — 仅负责 HTTP/TLS 服务器生命周期、动态配置订阅与各域路由装配。
 * 具体业务分别委托给 {@link AuthHttpHandler}、{@link FriendHttpHandler}、{@link AdminHttpHandler}。
 */
public class ApiVerticle extends VerticleBase {

  private static final Logger LOG = LoggerFactory.getLogger(ApiVerticle.class);

  /** HTTP JSON 请求体硬上限（1MB，媒体上传走对象存储 presigned PUT，不经此入口） */
  private static final long MAX_HTTP_BODY_BYTES = 1024L * 1024L;

  static final int RESET_MAX_ATTEMPTS = AuthHttpHandler.RESET_MAX_ATTEMPTS;

  enum ResetCodeOutcome {
    MATCHED_AND_CONSUMED,
    EXPIRED_OR_MISSING,
    WRONG_CODE,
    TOO_MANY_ATTEMPTS
  }

  private final SnowflakeIdGenerator snowflake;
  private int port;
  private HttpServer server;
  private AuthHttpHandler authHandler;

  public ApiVerticle(SnowflakeIdGenerator snowflake) {
    this.snowflake = snowflake;
  }

  @Override
  public Future<?> start() {
    this.port = ConfigHolder.getInt("api.http.port", 8888);
    Pool pgPool = PgPoolFactory.get(vertx);
    SessionRouteTable routeTable = new SessionRouteTable(vertx);
    DynamicConfigService dynamicConfig = new DynamicConfigService(vertx, new PgSystemConfigRepository(pgPool));
    ReloadableObjectPresigner reloadablePresigner = new ReloadableObjectPresigner(new MinioObjectPresigner());
    MediaUrlSigner mediaUrlSigner = new MinioMediaUrlSigner(reloadablePresigner);
    JwtTokenParser jwtParser = new JwtTokenParser(vertx);
    MailService mailService = new MailService(vertx);
    if (!mailService.configured()) {
      LOG.warn("邮件服务未配置（mail.host/mail.from 为空）：找回密码接口将返回 503");
    }

    authHandler = new AuthHttpHandler(
      vertx, new PgUserRepository(pgPool), jwtParser, mediaUrlSigner, mailService, snowflake);
    FriendHttpHandler friendHandler = new FriendHttpHandler(
      new PgFriendRepository(pgPool), jwtParser, routeTable, mediaUrlSigner);
    AdminHttpHandler adminHandler = new AdminHttpHandler(jwtParser, dynamicConfig);

    vertx.eventBus().<JsonObject>consumer(DynamicConfigService.RELOAD_EVENT_ADDRESS, msg -> {
      String scope = msg.body() != null ? msg.body().getString("scope", "") : "";
      dynamicConfig.reloadFromDb().onSuccess(ignored -> {
        if (DynamicConfigService.SCOPE_OSS.equals(scope) || scope.isEmpty()) {
          reloadablePresigner.reload(dynamicConfig.buildPresigner());
        }
      });
    });

    return dynamicConfig.reloadFromDb()
      .recover(err -> {
        LOG.warn("ApiVerticle 加载动态配置表失败，回退默认配置: {}", err.getMessage());
        return Future.succeededFuture(Map.of());
      })
      .compose(v -> {
        reloadablePresigner.reload(dynamicConfig.buildPresigner());
        return RedisFactory.get(vertx).connect();
      })
      .compose(v -> {
        Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create().setBodyLimit(MAX_HTTP_BODY_BYTES));
        router.get("/api/health").handler(this::health);
        // Prometheus 指标（seqsvr 客户端 + Vert.x 内建）；compose 端口绑 127.0.0.1，不外泄
        router.get("/metrics").handler(this::metrics);
        // LiveKit webhook 兜底（participant_left/room_finished）：验签在 CallService 侧完成
        router.post("/api/livekit/webhook").handler(this::livekitWebhook);

        authHandler.mount(router);
        friendHandler.mount(router);
        adminHandler.mount(router);

        // TLS：启用后客户端需使用 https://
        HttpServerOptions serverOptions = new HttpServerOptions();
        PemKeyCertOptions pem = TlsConfig.pemKeyCert();
        if (pem != null) {
          serverOptions.setSsl(true).setKeyCertOptions(pem);
        }
        server = vertx.createHttpServer(serverOptions);
        return server.requestHandler(router).listen(port)
          .onSuccess(v2 -> LOG.info("ApiVerticle 已启动，端口: {}（TLS={}）", port, TlsConfig.enabled()))
          .onFailure(e -> LOG.error("ApiVerticle 启动失败", e));
      });
  }

  @Override
  public Future<?> stop() {
    return server != null ? server.close() : Future.succeededFuture();
  }

  private void health(RoutingContext ctx) {
    ctx.json(new JsonObject().put("status", "ok"));
  }

  private void metrics(RoutingContext ctx) {
    ctx.response()
      .putHeader("content-type", "text/plain; version=0.0.4; charset=utf-8")
      .end(PomeloMetrics.scrape());
  }

  /**
   * POST /api/livekit/webhook — LiveKit 事件兜底。
   * 原始 body + Authorization 头经 EventBus 转给 CallService 验签处理，
   * 回复值为 HTTP 状态码。此端点不校验 JWT 登录态（LiveKit 的签名即凭证）。
   */
  private void livekitWebhook(RoutingContext ctx) {
    String body = ctx.body().asString();
    String auth = ctx.request().getHeader("Authorization");
    vertx.eventBus().<Integer>request("logic.call.webhook",
        new JsonObject().put("body", body == null ? "" : body).put("auth", auth))
      .onSuccess(reply -> ctx.response().setStatusCode(reply.body()).end())
      .onFailure(e -> ctx.response().setStatusCode(503).end());
  }

  /** 供单测直接校验认证限流 */
  boolean allowAuthRequest(String ip) {
    if (authHandler == null) {
      authHandler = new AuthHttpHandler(null, null, null, null, null, snowflake);
    }
    return authHandler.allowAuthRequest(ip);
  }

  /** 供单测与内部调用复用 Bearer JWT 鉴权 */
  static Future<Long> loginUserId(JwtTokenParser jwtParser, String authHeader) {
    return HttpApiSupport.loginUserId(jwtParser, authHeader);
  }

  /** 供单测验证找回密码验证码原子核销 */
  static Future<ResetCodeOutcome> consumeResetCode(
      Function<Request, Future<Response>> redisSender,
      long userId,
      String submittedCode,
      int maxAttempts,
      int tryTtlSeconds) {
    return AuthHttpHandler.consumeResetCode(redisSender, userId, submittedCode, maxAttempts, tryTtlSeconds)
      .map(o -> ResetCodeOutcome.valueOf(o.name()));
  }
}
