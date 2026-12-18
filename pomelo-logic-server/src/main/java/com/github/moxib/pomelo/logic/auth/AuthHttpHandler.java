package com.github.moxib.pomelo.logic.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.moxib.pomelo.common.ClientIpUtil;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.security.JwtTokenParser;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.logic.admin.DynamicConfigService;
import com.github.moxib.pomelo.logic.media.MediaUrlSigner;
import com.github.moxib.pomelo.logic.moderation.ModerationRepository;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.resilience.VertxRateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.Counter;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.hashing.HashingStrategy;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.fail;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.isBlank;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.loginUserId;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.ok;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.trimToEmpty;

/**
 * 认证、资料与密码找回 HTTP 处理器。
 */
public class AuthHttpHandler {

  private static final Logger LOG = LoggerFactory.getLogger(AuthHttpHandler.class);

  private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
  public static final int RESET_MAX_ATTEMPTS = 5;
  public static final String INVALID_CREDENTIALS_MSG = "用户名或密码错误";

  private static final int AUTH_RATE_LIMIT_MAX = 30;
  private static final Duration AUTH_RATE_LIMIT_WINDOW = Duration.ofSeconds(60);
  private static final int AUTH_RATE_LIMIT_MAX_IPS = 10_000;
  private static final RateLimiterConfig AUTH_RATE_LIMIT_CONFIG =
    VertxRateLimiter.nonBlockingConfig(AUTH_RATE_LIMIT_MAX, AUTH_RATE_LIMIT_WINDOW);
  private static final Counter AUTH_RATE_LIMIT_REJECTED =
    PomeloMetrics.counter("pomelo.http.auth.ratelimit.rejected");

  private static final String AUTH_RATE_LIMIT_PREFIX = "ratelimit:auth:";
  private static final String AUTH_RATE_LIMIT_LUA = """
    local count = redis.call('INCR', KEYS[1])
    if count == 1 then
      redis.call('PEXPIRE', KEYS[1], tonumber(ARGV[1]))
    end
    return count
    """;

  public static final String CONSUME_RESET_CODE_LUA = """
    local stored = redis.call('GET', KEYS[1])
    if not stored then
      return 0
    end
    if stored == ARGV[1] then
      redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
      return 1
    end
    local attempts = redis.call('INCR', KEYS[2])
    if attempts == 1 then
      redis.call('EXPIRE', KEYS[2], tonumber(ARGV[3]))
    end
    if attempts >= tonumber(ARGV[2]) then
      redis.call('DEL', KEYS[1], KEYS[2])
      return -2
    end
    return -1
    """;

  public enum ResetCodeOutcome {
    MATCHED_AND_CONSUMED,
    EXPIRED_OR_MISSING,
    WRONG_CODE,
    TOO_MANY_ATTEMPTS
  }

  private final Vertx vertx;
  private final UserRepository userRepo;
  private final JwtTokenParser jwtParser;
  private final MediaUrlSigner mediaUrlSigner;
  private final MailService mailService;
  private final SnowflakeIdGenerator snowflake;
  private final ModerationRepository moderationRepo;
  private final HashingStrategy strategy = HashingStrategy.load();
  private final SecureRandom random = new SecureRandom();
  private final Cache<String, RateLimiter> authRateLimiters = Caffeine.newBuilder()
    .maximumSize(AUTH_RATE_LIMIT_MAX_IPS)
    .expireAfterAccess(Duration.ofMinutes(5))
    .build();

  public AuthHttpHandler(
      Vertx vertx,
      UserRepository userRepo,
      JwtTokenParser jwtParser,
      MediaUrlSigner mediaUrlSigner,
      MailService mailService,
      SnowflakeIdGenerator snowflake) {
    this(vertx, userRepo, jwtParser, mediaUrlSigner, mailService, snowflake, null);
  }

  public AuthHttpHandler(
      Vertx vertx,
      UserRepository userRepo,
      JwtTokenParser jwtParser,
      MediaUrlSigner mediaUrlSigner,
      MailService mailService,
      SnowflakeIdGenerator snowflake,
      ModerationRepository moderationRepo) {
    this.vertx = vertx;
    this.userRepo = userRepo;
    this.jwtParser = jwtParser;
    this.mediaUrlSigner = mediaUrlSigner;
    this.mailService = mailService;
    this.snowflake = snowflake;
    this.moderationRepo = moderationRepo;
  }

  public void mount(Router router) {
    router.post("/api/user/register").handler(ctx -> withRateLimit(ctx, this::register));
    router.post("/api/user/login").handler(ctx -> withRateLimit(ctx, this::login));
    router.post("/api/user/refresh").handler(ctx -> withRateLimit(ctx, this::refresh));
    router.post("/api/user/logout").handler(this::logout);
    router.post("/api/user/change-password").handler(this::changePassword);
    router.post("/api/user/bind-email").handler(this::bindEmail);
    router.post("/api/user/password-reset/request").handler(ctx -> withRateLimit(ctx, this::passwordResetRequest));
    router.post("/api/user/password-reset/confirm").handler(ctx -> withRateLimit(ctx, this::passwordResetConfirm));
    router.get("/api/legal/terms").handler(this::terms);
    router.get("/api/user/:userId/profile").handler(this::profile);
  }

  private void register(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    if (body == null) {
      fail(ctx, 400, "请求体不能为空");
      return;
    }
    String userName = body.getString("userName");
    String nickname = body.getString("nickname", userName);
    String password = body.getString("password");
    String avatar = body.getString("avatar", "");
    String email = trimToEmpty(body.getString("email"));

    if (isBlank(userName) || isBlank(password)) {
      fail(ctx, 400, "userName 和 password 不能为空");
      return;
    }
    if (!email.isEmpty() && !EMAIL_PATTERN.matcher(email).matches()) {
      fail(ctx, 400, "邮箱格式不正确");
      return;
    }

    long id = snowflake.nextId();
    String userId = String.valueOf(id);
    String hash = hashPassword(password);
    long now = System.currentTimeMillis();

    userRepo.insertUser(id, userName, nickname, avatar, email, hash, now)
      .onSuccess(inserted -> {
        if (inserted) {
          TokenService ts = TokenService.get(vertx);
          String token = ts.generate(userId, userName, nickname, "");
          LOG.info("注册成功: userId={} userName={} hasEmail={}", userId, userName, !email.isEmpty());
          JsonObject resp = new JsonObject()
            .put("userId", userId)
            .put("userName", userName)
            .put("isAdmin", DynamicConfigService.isAdmin(id))
            .put("token", token)
            .put("expiresIn", ts.getTtlSeconds());
          ts.generateRefreshToken(userId, userName, nickname, "")
            .onSuccess(rt -> ok(ctx, 201, resp.put("refreshToken", rt)))
            .onFailure(err -> {
              LOG.warn("注册签发 refreshToken 失败（降级仅返回 accessToken）: {}", err.getMessage());
              ok(ctx, 201, resp);
            });
        } else {
          fail(ctx, 409, "用户名已存在");
        }
      })
      .onFailure(e -> fail(ctx, 500, "注册失败"));
  }

  private void login(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    if (body == null) {
      fail(ctx, 400, "请求体不能为空");
      return;
    }
    String userName = body.getString("userName");
    String password = body.getString("password");
    if (isBlank(userName) || isBlank(password)) {
      fail(ctx, 400, "userName 和 password 不能为空");
      return;
    }

    userRepo.findByUserName(userName)
      .onSuccess(user -> {
        if (user == null || !strategy.verify(user.passwordHash(), password)) {
          fail(ctx, 401, INVALID_CREDENTIALS_MSG);
          return;
        }
        String userId = String.valueOf(user.id());
        String platform = body.getString("platform", "");
        checkNotBanned(user.id()).onSuccess(ban -> {
          if (ban != null) {
            String msg = isBlank(ban.reason()) ? "账号已被封禁" : "账号已被封禁：" + ban.reason();
            fail(ctx, 403, msg);
            return;
          }
          TokenService ts = TokenService.get(vertx);
          String token = ts.generate(userId, user.userName(), user.nickname(), platform);
          JsonObject resp = new JsonObject()
            .put("userId", userId)
            .put("userName", user.userName())
            .put("nickname", user.nickname())
            .put("avatar", mediaUrlSigner.signAvatar(user.avatar()))
            .put("signature", user.signature())
            .put("email", user.email() == null ? "" : user.email())
            .put("isAdmin", DynamicConfigService.isAdmin(user.id()))
            .put("token", token)
            .put("expiresIn", ts.getTtlSeconds());
          ts.generateRefreshToken(userId, user.userName(), user.nickname(), platform)
            .onSuccess(rt -> ok(ctx, 200, resp.put("refreshToken", rt)))
            .onFailure(err -> {
              LOG.warn("登录签发 refreshToken 失败（降级仅返回 accessToken）: {}", err.getMessage());
              ok(ctx, 200, resp);
            });
        }).onFailure(e -> fail(ctx, 500, "登录失败"));
      })
      .onFailure(e -> fail(ctx, 500, "登录失败"));
  }

  private void refresh(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    String refreshToken = body == null ? null : body.getString("refreshToken");
    if (isBlank(refreshToken)) {
      fail(ctx, 400, "refreshToken 不能为空");
      return;
    }
    TokenService ts = TokenService.get(vertx);
    ts.rotateRefreshToken(refreshToken)
      .onSuccess(pair -> {
        if (pair == null) {
          fail(ctx, 401, "refreshToken 无效或已过期");
          return;
        }
        long uid = Long.parseLong(pair.userId());
        checkNotBanned(uid).onSuccess(ban -> {
          if (ban != null) {
            ts.revokeRefreshToken(pair.refreshToken());
            String msg = isBlank(ban.reason()) ? "账号已被封禁" : "账号已被封禁：" + ban.reason();
            fail(ctx, 403, msg);
            return;
          }
          ok(ctx, 200, new JsonObject()
            .put("token", pair.accessToken())
            .put("refreshToken", pair.refreshToken())
            .put("expiresIn", pair.expiresIn()));
        }).onFailure(e -> fail(ctx, 500, "刷新令牌失败"));
      })
      .onFailure(e -> fail(ctx, 500, "刷新令牌失败"));
  }

  private void logout(RoutingContext ctx) {
    TokenService ts = TokenService.get(vertx);
    String auth = ctx.request().getHeader("Authorization");
    String accessToken = (auth != null && auth.startsWith("Bearer ")) ? auth.substring(7).trim() : null;
    JsonObject body = ctx.body().asJsonObject();
    String refreshToken = body == null ? null : body.getString("refreshToken");
    Future<Void> f1 = !isBlank(accessToken) ? ts.blacklist(accessToken).recover(e -> Future.succeededFuture()) : Future.succeededFuture();
    Future<Void> f2 = !isBlank(refreshToken) ? ts.revokeRefreshToken(refreshToken).recover(e -> Future.succeededFuture()) : Future.succeededFuture();
    Future.all(f1, f2).onComplete(ar -> ok(ctx, 200, new JsonObject().put("message", "已登出")));
  }

  private Future<ModerationRepository.BanInfo> checkNotBanned(long userId) {
    if (moderationRepo == null) {
      return Future.succeededFuture(null);
    }
    return moderationRepo.findActiveBan(userId, System.currentTimeMillis());
  }

  private void profile(RoutingContext ctx) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(v -> lookupProfile(ctx))
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void lookupProfile(RoutingContext ctx) {
    String userId = ctx.pathParam("userId");
    long id;
    try {
      id = Long.parseLong(userId);
    } catch (NumberFormatException e) {
      fail(ctx, 400, "无效的 userId");
      return;
    }
    userRepo.findById(id)
      .onSuccess(user -> {
        if (user == null) {
          fail(ctx, 404, "用户不存在");
          return;
        }
        ok(ctx, 200, new JsonObject()
          .put("userId", String.valueOf(user.id()))
          .put("userName", user.userName())
          .put("nickname", user.nickname())
          .put("avatar", mediaUrlSigner.signAvatar(user.avatar()))
          .put("signature", user.signature())
          .put("status", user.status())
          .put("createdAt", user.createdAt()));
      })
      .onFailure(e -> fail(ctx, 500, "查询失败"));
  }

  private void changePassword(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    String oldPassword = body == null ? null : body.getString("oldPassword");
    String newPassword = body == null ? null : body.getString("newPassword");
    if (isBlank(oldPassword) || isBlank(newPassword) || newPassword.length() < 6) {
      fail(ctx, 400, "新密码至少 6 位");
      return;
    }
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(id -> userRepo.findPasswordHash(id)
        .onSuccess(hash -> {
          if (hash == null) {
            fail(ctx, 404, "用户不存在");
            return;
          }
          if (!strategy.verify(hash, oldPassword)) {
            fail(ctx, 401, "原密码错误");
            return;
          }
          userRepo.updatePassword(id, hashPassword(newPassword), System.currentTimeMillis())
            .onSuccess(v -> {
              TokenService.get(vertx).revokeUserTokensBeforeNow(id);
              ok(ctx, 200, new JsonObject().put("message", "密码已修改"));
            })
            .onFailure(e -> fail(ctx, 500, "修改失败"));
        })
        .onFailure(e -> fail(ctx, 500, "修改失败")))
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void terms(RoutingContext ctx) {
    ok(ctx, 200, new JsonObject()
      .put("title", TermsOfService.TITLE)
      .put("version", TermsOfService.VERSION)
      .put("content", TermsOfService.CONTENT));
  }

  private void bindEmail(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    String email = body == null ? null : trimToEmpty(body.getString("email"));
    if (email == null || email.isEmpty() || !EMAIL_PATTERN.matcher(email).matches()) {
      fail(ctx, 400, "邮箱格式不正确");
      return;
    }
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(id -> userRepo.updateEmail(id, email, System.currentTimeMillis())
        .onSuccess(v -> {
          LOG.info("邮箱已绑定: userId={}", id);
          ok(ctx, 200, new JsonObject().put("message", "邮箱已绑定").put("email", email));
        })
        .onFailure(e -> {
          if (e.getMessage() != null && e.getMessage().contains("idx_user_email")) {
            fail(ctx, 409, "该邮箱已被其他账号绑定");
          } else {
            fail(ctx, 500, "绑定失败");
          }
        }))
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void passwordResetRequest(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    String userName = body == null ? null : trimToEmpty(body.getString("userName"));
    if (userName == null || userName.isEmpty()) {
      fail(ctx, 400, "userName 不能为空");
      return;
    }
    if (!mailService.configured()) {
      fail(ctx, 503, "邮件服务未配置，无法发送验证码（请联系管理员）");
      return;
    }
    userRepo.findByUserName(userName)
      .onSuccess(user -> {
        if (user == null) {
          fail(ctx, 404, "用户名不存在");
          return;
        }
        long id = user.id();
        String email = user.email();
        if (email == null || email.isBlank()) {
          fail(ctx, 400, "该账号未绑定邮箱，请先登录后在设置中绑定");
          return;
        }
        String cooldownKey = resetKey("cd", id);
        redis().send(Request.cmd(Command.SET).arg(cooldownKey).arg("1")
            .arg("EX").arg(mailService.sendCooldownSeconds()).arg("NX"))
          .onSuccess(resp -> {
            if (resp == null || resp.toString().equals("null")) {
              fail(ctx, 429, "请求过于频繁，请稍后再试");
              return;
            }
            String code = String.format("%06d", random.nextInt(1_000_000));
            redis().send(Request.cmd(Command.SET).arg(resetKey("code", id)).arg(code)
                .arg("EX").arg(mailService.codeTtlSeconds()))
              .onFailure(e -> LOG.warn("验证码写入 Redis 失败", e));
            redis().send(Request.cmd(Command.DEL).arg(resetKey("try", id)))
              .onFailure(e -> { });
            long ttlMinutes = Math.max(1, mailService.codeTtlSeconds() / 60);
            mailService.send(email, "Pomelo 找回密码验证码",
                "你的验证码是：" + code + "\n\n" + ttlMinutes + " 分钟内有效，请勿转发给他人。\n"
                  + "若非本人操作，请忽略本邮件。")
              .onSuccess(v -> ok(ctx, 200, new JsonObject()
                .put("message", "验证码已发送至 " + maskEmail(email) + "，请查收（含垃圾箱）")
                .put("email", maskEmail(email))
                .put("ttlSeconds", mailService.codeTtlSeconds())))
              .onFailure(e -> {
                LOG.warn("找回密码验证码发送失败，释放冷却键: userId={} err={}", id, e.getMessage());
                redis().send(Request.cmd(Command.DEL).arg(cooldownKey).arg(resetKey("code", id)))
                  .onFailure(delErr -> LOG.warn("释放找回密码冷却键失败: userId={}", id, delErr));
                fail(ctx, 502, "验证码发送失败，请稍后重试");
              });
          })
          .onFailure(e -> {
            LOG.warn("冷却检查失败（Redis 异常）", e);
            fail(ctx, 500, "服务暂不可用，请稍后重试");
          });
      })
      .onFailure(e -> fail(ctx, 500, "服务暂不可用，请稍后重试"));
  }

  private void passwordResetConfirm(RoutingContext ctx) {
    JsonObject body = ctx.body().asJsonObject();
    String userName = body == null ? null : trimToEmpty(body.getString("userName"));
    String code = body == null ? null : trimToEmpty(body.getString("code"));
    String newPassword = body == null ? null : body.getString("newPassword");
    if (userName == null || userName.isEmpty() || code == null || code.isEmpty()) {
      fail(ctx, 400, "userName 和 code 不能为空");
      return;
    }
    if (newPassword == null || newPassword.length() < 6) {
      fail(ctx, 400, "新密码至少 6 位");
      return;
    }
    userRepo.findByUserName(userName)
      .onSuccess(user -> {
        if (user == null) {
          fail(ctx, 404, "用户名不存在");
          return;
        }
        long id = user.id();
        consumeResetCode(redis()::send, id, code, RESET_MAX_ATTEMPTS, mailService.codeTtlSeconds())
          .onSuccess(outcome -> {
            switch (outcome) {
              case EXPIRED_OR_MISSING -> fail(ctx, 400, "验证码已过期，请重新获取");
              case WRONG_CODE -> fail(ctx, 401, "验证码错误");
              case TOO_MANY_ATTEMPTS -> fail(ctx, 429, "错误次数过多，验证码已作废，请重新获取");
              case MATCHED_AND_CONSUMED -> userRepo.updatePassword(id, hashPassword(newPassword), System.currentTimeMillis())
                .onSuccess(v -> {
                  TokenService.get(vertx).revokeUserTokensBeforeNow(id);
                  LOG.info("找回密码成功: userId={}", id);
                  ok(ctx, 200, new JsonObject().put("message", "密码已重置，请用新密码登录"));
                })
                .onFailure(e -> fail(ctx, 500, "重置失败"));
            }
          })
          .onFailure(e -> fail(ctx, 500, "服务暂不可用，请稍后重试"));
      })
      .onFailure(e -> fail(ctx, 500, "服务暂不可用，请稍后重试"));
  }

  /**
   * 原子校验并一次性核销找回密码验证码，防止并发提交同一验证码多次改密。
   */
  public static Future<ResetCodeOutcome> consumeResetCode(
      Function<Request, Future<Response>> redisSender,
      long userId,
      String submittedCode,
      int maxAttempts,
      int tryTtlSeconds) {
    Request eval = Request.cmd(Command.EVAL)
      .arg(CONSUME_RESET_CODE_LUA)
      .arg("3")
      .arg(resetKey("code", userId))
      .arg(resetKey("try", userId))
      .arg(resetKey("cd", userId))
      .arg(submittedCode)
      .arg(Integer.toString(maxAttempts))
      .arg(Integer.toString(Math.max(1, tryTtlSeconds)));
    return redisSender.apply(eval).map(resp -> {
      long result = resp == null ? 0L : resp.toLong();
      if (result == 1L) {
        return ResetCodeOutcome.MATCHED_AND_CONSUMED;
      }
      if (result == -2L) {
        return ResetCodeOutcome.TOO_MANY_ATTEMPTS;
      }
      if (result == -1L) {
        return ResetCodeOutcome.WRONG_CODE;
      }
      return ResetCodeOutcome.EXPIRED_OR_MISSING;
    });
  }

  public boolean allowAuthRequest(String ip) {
    return rateLimiterForIp(ip).acquirePermission();
  }

  private void withRateLimit(RoutingContext ctx, Handler<RoutingContext> delegate) {
    String ip = ClientIpUtil.resolve(ctx.request());
    if (vertx != null && ConfigHolder.getBoolean("auth.rateLimit.distributed", false)) {
      checkDistributedRateLimit(ip).onComplete(ar -> {
        if (ar.succeeded()) {
          if (Boolean.TRUE.equals(ar.result())) {
            invokeAuthDelegate(ctx, ip, delegate);
          } else {
            AUTH_RATE_LIMIT_REJECTED.increment();
            fail(ctx, 429, "请求过于频繁，请稍后再试");
          }
          return;
        }
        // Redis 不可用时降级为本机 Caffeine 限流，避免阻塞正常登录
        LOG.debug("分布式认证限流降级本机 ip={}: {}", ip, ar.cause().getMessage());
        applyLocalRateLimit(ctx, ip, delegate);
      });
      return;
    }
    applyLocalRateLimit(ctx, ip, delegate);
  }

  private Future<Boolean> checkDistributedRateLimit(String ip) {
    Request req = Request.cmd(Command.EVAL)
      .arg(AUTH_RATE_LIMIT_LUA)
      .arg("1")
      .arg(AUTH_RATE_LIMIT_PREFIX + ip)
      .arg(Long.toString(AUTH_RATE_LIMIT_WINDOW.toMillis()));
    return redis().send(req).map(resp -> resp != null && resp.toLong() <= AUTH_RATE_LIMIT_MAX);
  }

  private void applyLocalRateLimit(RoutingContext ctx, String ip, Handler<RoutingContext> delegate) {
    RateLimiter limiter = rateLimiterForIp(ip);
    VertxRateLimiter.<Void>executeFuture(limiter, () -> {
      delegate.handle(ctx);
      return Future.succeededFuture();
    }, vertx).onFailure(err -> {
      if (err instanceof RequestNotPermitted) {
        AUTH_RATE_LIMIT_REJECTED.increment();
        fail(ctx, 429, "请求过于频繁，请稍后再试");
        return;
      }
      LOG.error("认证请求处理异常 ip={}", ip, err);
      if (!ctx.response().ended()) {
        fail(ctx, 500, "服务器内部错误");
      }
    });
  }

  private void invokeAuthDelegate(RoutingContext ctx, String ip, Handler<RoutingContext> delegate) {
    try {
      delegate.handle(ctx);
    } catch (Exception err) {
      LOG.error("认证请求处理异常 ip={}", ip, err);
      if (!ctx.response().ended()) {
        fail(ctx, 500, "服务器内部错误");
      }
    }
  }

  private RateLimiter rateLimiterForIp(String ip) {
    return authRateLimiters.get(ip, k -> RateLimiter.of("auth:" + k, AUTH_RATE_LIMIT_CONFIG));
  }

  private String hashPassword(String password) {
    byte[] salt = new byte[32];
    random.nextBytes(salt);
    String saltStr = Base64.getEncoder().encodeToString(salt);
    return strategy.hash("pbkdf2", null, saltStr, password);
  }

  private static String resetKey(String kind, long userId) {
    return "pwdreset:" + kind + ":" + userId;
  }

  public static String maskEmail(String email) {
    if (email == null || email.isEmpty()) {
      return "";
    }
    int at = email.indexOf('@');
    if (at <= 1) {
      return "*" + (at >= 0 ? email.substring(at) : "");
    }
    return email.charAt(0) + "***" + email.substring(at);
  }

  private RedisFactory redis() {
    return RedisFactory.get(vertx);
  }
}
