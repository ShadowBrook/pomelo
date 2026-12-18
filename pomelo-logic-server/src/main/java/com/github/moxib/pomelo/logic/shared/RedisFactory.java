package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisClientType;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.RedisRole;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 * Redis 连接工厂（单例，基于 Vert.x {@link Redis} 托管连接池）。
 * <p>
 * 生产禁止缓存单条 {@code RedisConnection}：主从切换或网络闪断后单连接不会自动恢复，
 * 会导致全节点鉴权黑名单、workerId 续期、通话态与流式 AI 全部永久失效。
 * 统一通过 {@link #send(Request)} / {@link #batch(List)} 走连接池，由客户端自动借还与重连。
 */
public final class RedisFactory {

  private static final Logger LOG = LoggerFactory.getLogger(RedisFactory.class);

  private static volatile RedisFactory instance;
  private final Redis redis;
  private volatile boolean connected;

  private RedisFactory(Vertx vertx) {
    String rawUri = ConfigHolder.getString("redis.uri", "redis://localhost:6379");
    String rawType = ConfigHolder.getString("redis.type", "STANDALONE");
    String masterName = ConfigHolder.getString("redis.masterName", "mymaster");
    RedisOptions options = new RedisOptions()
      .setType(parseType(rawType))
      .setMaxPoolSize(ConfigHolder.getInt("redis.maxPoolSize", 16))
      .setMaxPoolWaiting(ConfigHolder.getInt("redis.maxWaitingHandlers", 128))
      .setMaxWaitingHandlers(ConfigHolder.getInt("redis.maxWaitingHandlers", 128));
    if (options.getType() == RedisClientType.SENTINEL) {
      options.setMasterName(masterName).setRole(RedisRole.MASTER);
    }
    if (ConfigHolder.getBoolean("redis.ssl.trustAll", false)) {
      options.getNetClientOptions().setTrustAll(true);
    }
    if (rawUri != null && !rawUri.isBlank()) {
      for (String part : rawUri.split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          options.addConnectionString(trimmed);
        }
      }
    }
    this.redis = Redis.createClient(vertx, options);
    LOG.info("RedisFactory 初始化完成: type={} maxPoolSize={}", options.getType(), options.getMaxPoolSize());
  }

  private static RedisClientType parseType(String raw) {
    if (raw == null || raw.isBlank()) {
      return RedisClientType.STANDALONE;
    }
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "SENTINEL" -> RedisClientType.SENTINEL;
      case "CLUSTER" -> RedisClientType.CLUSTER;
      default -> RedisClientType.STANDALONE;
    };
  }

  /** 获取单例 */
  public static RedisFactory get(Vertx vertx) {
    if (instance == null) {
      synchronized (RedisFactory.class) {
        if (instance == null) {
          instance = new RedisFactory(vertx);
        }
      }
    }
    return instance;
  }

  /** 返回当前单例（未初始化时为 null） */
  public static RedisFactory current() {
    return instance;
  }

  /** 启动时探测 Redis 连通性（后续请求均由连接池自动借还与重连） */
  public Future<Void> connect() {
    return ping().compose(ok -> {
      if (ok) {
        this.connected = true;
        LOG.info("RedisFactory 连通性校验通过");
        return Future.<Void>succeededFuture();
      }
      return Future.<Void>failedFuture("Redis PING 返回异常");
    }).onFailure(e -> {
      this.connected = false;
      LOG.error("RedisFactory 连接失败", e);
    });
  }

  /** 探活：供启动校验与 Readiness 探针复用 */
  public Future<Boolean> ping() {
    return redis.send(Request.cmd(Command.PING))
      .map(resp -> {
        boolean ok = resp != null && "PONG".equalsIgnoreCase(resp.toString());
        this.connected = ok;
        return ok;
      })
      .recover(err -> {
        this.connected = false;
        return Future.failedFuture(err);
      });
  }

  public boolean isConnected() {
    return connected;
  }

  /** 通过托管连接池发送单条命令（自动重连与故障淘汰坏连接） */
  public Future<Response> send(Request request) {
    return redis.send(request);
  }

  /** 通过托管连接池批量发送命令 */
  public Future<List<Response>> batch(List<Request> requests) {
    return redis.batch(requests);
  }

  /** 获取底层 Redis 客户端 */
  public Redis getRedis() {
    return redis;
  }

  /** 关闭连接池（应用停机时调用） */
  public void close() {
    connected = false;
    redis.close();
    synchronized (RedisFactory.class) {
      if (instance == this) {
        instance = null;
      }
    }
    LOG.info("RedisFactory 已关闭");
  }
}
