package com.github.moxib.pomelo.logic.ai;

import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.llm.LlmMessage;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * {@link AiStateStore} 的 Redis 实现。键布局见接口注释。
 * 上下文以 List 存每条消息的 JSON，写时 RPUSH + LTRIM + EXPIRE 一次批处理。
 */
public class RedisAiStateStore implements AiStateStore {

  private static final String HISTORY_PREFIX = "ai:history:";
  private static final String QUOTA_PREFIX = "ai:quota:";
  private static final String INFLIGHT_PREFIX = "ai:inflight:";

  /** 令牌匹配才删除：过期后被新流接管的锁不属于本流 */
  private static final String RELEASE_LUA = """
    if redis.call('GET', KEYS[1]) == ARGV[1] then
      return redis.call('DEL', KEYS[1])
    end
    return 0
    """;

  /** 日配额原子递增并在首次创建时绑定 TTL，避免 INCR 与 EXPIRE 之间断连留下永不过期死键 */
  private static final String ACQUIRE_QUOTA_LUA = """
    local used = redis.call('INCR', KEYS[1])
    if used == 1 then
      redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))
    end
    return used
    """;

  /** 上下文保留时长：一天没用就丢弃，避免长期占内存 */
  private static final long HISTORY_TTL_SECONDS = 86_400;
  /** 配额键保留两天（跨日边界读取不丢） */
  private static final long QUOTA_TTL_SECONDS = 172_800;

  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

  private final Function<Request, Future<Response>> sender;

  public RedisAiStateStore(RedisFactory redis) {
    this.sender = redis::send;
  }

  /** 连接来源可注入：测试用真实 Redis 的直连，不依赖单例 RedisFactory */
  RedisAiStateStore(Supplier<RedisConnection> connections) {
    this.sender = req -> {
      RedisConnection conn = connections.get();
      if (conn == null) {
        return Future.failedFuture("Redis 未连接");
      }
      return conn.send(req);
    };
  }

  @Override
  public Future<List<LlmMessage>> history(long userId, int maxTurns) {
    if (maxTurns <= 0) {
      return Future.succeededFuture(List.of());
    }
    return send(Request.cmd(Command.LRANGE).arg(HISTORY_PREFIX + userId)
        .arg(Integer.toString(-2 * maxTurns)).arg("-1"))
      .map(resp -> {
        List<LlmMessage> out = new ArrayList<>();
        if (resp == null) {
          return out;
        }
        for (Response item : resp) {
          if (item == null) {
            continue;
          }
          JsonObject json = new JsonObject(item.toString());
          out.add(new LlmMessage(json.getString("role"), json.getString("content")));
        }
        return out;
      });
  }

  @Override
  public Future<Void> appendHistory(long userId, String userText, String answer, int maxTurns) {
    if (maxTurns <= 0 || answer == null || answer.isEmpty()) {
      return Future.succeededFuture();
    }
    String key = HISTORY_PREFIX + userId;
    return send(Request.cmd(Command.RPUSH).arg(key)
        .arg(message(LlmMessage.user(userText)))
        .arg(message(LlmMessage.assistant(answer))))
      .compose(v -> send(Request.cmd(Command.LTRIM).arg(key)
        .arg(Integer.toString(-2 * maxTurns)).arg("-1")))
      .compose(v -> send(Request.cmd(Command.EXPIRE).arg(key).arg(HISTORY_TTL_SECONDS)))
      .mapEmpty();
  }

  @Override
  public Future<Boolean> tryAcquireDailyQuota(long userId, int dailyLimit) {
    if (dailyLimit <= 0) {
      return Future.succeededFuture(true);
    }
    String key = QUOTA_PREFIX + userId + ":" + LocalDate.now().format(DAY);
    return send(Request.cmd(Command.EVAL).arg(ACQUIRE_QUOTA_LUA).arg("1")
        .arg(key).arg(Long.toString(QUOTA_TTL_SECONDS)))
      .map(resp -> resp != null && resp.toLong() <= dailyLimit);
  }

  @Override
  public Future<String> tryAcquireStreamSlot(long userId, long ttlMs) {
    String key = INFLIGHT_PREFIX + userId;
    String token = UUID.randomUUID().toString();
    return send(Request.cmd(Command.SET).arg(key).arg(token).arg("NX").arg("PX").arg(ttlMs))
      .map(resp -> resp != null && "OK".equalsIgnoreCase(resp.toString()) ? token : null)
      .otherwise(v -> null);
  }

  @Override
  public Future<Void> releaseStreamSlot(long userId, String token) {
    return send(Request.cmd(Command.EVAL).arg(RELEASE_LUA).arg("1")
        .arg(INFLIGHT_PREFIX + userId).arg(token))
      .mapEmpty();
  }

  private static JsonObject toJson(LlmMessage m) {
    return new JsonObject().put("role", m.role()).put("content", m.content());
  }

  private static String message(LlmMessage m) {
    return toJson(m).encode();
  }

  private Future<Response> send(Request req) {
    return sender.apply(req);
  }
}
