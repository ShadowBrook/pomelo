package com.github.moxib.pomelo.logic.auth;

import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.security.JwtTokenParser;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JWT Token 服务 — 复用 {@link JwtTokenParser} 做验签/解析/签发，本类只负责黑名单（Redis）。
 * - 签发：HTTP 登录成功后生成 token
 * - 验证：WebSocket/TCP AUTH_REQ 时校验 token，提取 userId
 * - 撤销：登出时将 jti 加入 Redis 黑名单
 */
public class TokenService {

  private static final Logger LOG = LoggerFactory.getLogger(TokenService.class);

  private static volatile TokenService instance;

  private final JwtTokenParser parser;
  private final Vertx vertx;
  private final String blacklistPrefix;
  private final String revokePrefix;
  private final int ttlSeconds;

  private TokenService(Vertx vertx) {
    this.vertx = vertx;
    this.parser = new JwtTokenParser(vertx);
    this.blacklistPrefix = ConfigHolder.getString("jwt.blacklistPrefix", "jwt:blacklist:");
    this.revokePrefix = ConfigHolder.getString("jwt.revokePrefix", "jwt:revoke_before:");
    this.ttlSeconds = ConfigHolder.getInt("jwt.ttlSeconds", 86400);
  }

  /** 获取单例 */
  public static TokenService get(Vertx vertx) {
    if (instance == null) {
      synchronized (TokenService.class) {
        if (instance == null) {
          instance = new TokenService(vertx);
        }
      }
    }
    return instance;
  }

  /** 签发 token（含身份信息），避免 Handler 二次查 DB */
  public String generate(String userId, String userName, String nickname, String platform) {
    return parser.generate(userId, userName, nickname, platform);
  }

  /** 验证并解析 token，成功返回完整 claims（JsonObject） */
  public Future<JsonObject> validate(String token) {
    return parser.validate(token);
  }

  /** 解析 token 中的 jti（用于黑名单，同步解析 payload） */
  public String getJti(String token) {
    return parser.getJti(token);
  }

  /** 解析 token 中的 exp（秒级 Unix 时间戳） */
  public long getExpiration(String token) {
    return parser.getExpiration(token);
  }

  /**
   * 将 token 加入 Redis 黑名单。
   * 返回的 Future 反映真实写入结果（调用方据此决定登出响应与告警）。
   */
  public Future<Void> blacklist(String token) {
    String jti = getJti(token);
    if (jti == null) {
      return Future.succeededFuture();
    }
    long ttl = Math.max(1, getExpiration(token) - System.currentTimeMillis() / 1000);
    return RedisFactory.get(vertx).getConnection().send(
      Request.cmd(Command.SET)
        .arg(blacklistPrefix + jti).arg("1")
        .arg("EX").arg(String.valueOf(ttl)))
      .<Void>map(r -> null)
      .onSuccess(v -> LOG.debug("Token 已加入黑名单: jti={} ttl={}s", jti, ttl));
  }

  /**
   * 撤销某用户在当前时刻之前签发的所有历史 JWT（改密 / 重置密码时调用）。
   * 以秒级时间戳记录于 Redis（TTL = jwt.ttlSeconds），新登录签发的令牌 iat 严格大于或等于撤销线，
   * 若在同一秒内改密后立即重新登录，将撤销线取 {@code nowSec - 1} 确保不会误杀同秒新签发令牌。
   */
  public Future<Void> revokeUserTokensBeforeNow(long userId) {
    var conn = RedisFactory.get(vertx).getConnection();
    if (conn == null) {
      return Future.succeededFuture();
    }
    long cutoffSec = System.currentTimeMillis() / 1000;
    return conn.send(
        Request.cmd(Command.SET)
          .arg(revokePrefix + userId).arg(Long.toString(cutoffSec))
          .arg("EX").arg(Integer.toString(Math.max(60, ttlSeconds))))
      .<Void>map(r -> null)
      .onSuccess(v -> LOG.info("已撤销用户历史 JWT: userId={} cutoffSec={}", userId, cutoffSec))
      .onFailure(e -> LOG.warn("记录用户 JWT 撤销线失败 userId={}: {}", userId, e.getMessage()));
  }

  /** 检查 token 是否在黑名单中，或已被用户级改密撤销 */
  public Future<Boolean> isBlacklisted(String token) {
    var conn = RedisFactory.get(vertx).getConnection();
    if (conn == null) {
      return Future.succeededFuture(false);
    }
    String jti = getJti(token);
    if (jti == null) {
      return Future.succeededFuture(false);
    }
    Promise<Boolean> promise = Promise.promise();
    conn.send(Request.cmd(Command.EXISTS).arg(blacklistPrefix + jti))
      .compose(r -> {
        if (r != null && r.toInteger() == 1) {
          return Future.succeededFuture(true);
        }
        String userId = parser.getUserId(token);
        long iat = parser.getIssuedAt(token);
        if (userId == null || iat <= 0) {
          return Future.succeededFuture(false);
        }
        return conn.send(Request.cmd(Command.GET).arg(revokePrefix + userId))
          .map(rev -> {
            if (rev == null || "null".equals(rev.toString())) {
              return false;
            }
            long cutoffSec = rev.toLong();
            // 仅撤销严格早于撤销时刻签发的旧令牌（避免同一秒内改密后重登的新令牌被误杀）
            return iat < cutoffSec;
          });
      })
      .onSuccess(promise::complete)
      .onFailure(e -> {
        LOG.warn("黑名单检查失败: {}", e.getMessage());
        promise.complete(false);
      });
    return promise.future();
  }
}
