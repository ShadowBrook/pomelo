package com.github.moxib.pomelo.logic.infrastructure;

import com.github.moxib.pomelo.llm.LlmMessage;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link AiStateStore} 的 Redis 实现。键布局见接口注释。
 * 上下文以 List 存每条消息的 JSON，写时 RPUSH + LTRIM + EXPIRE 一次批处理。
 */
public class RedisAiStateStore implements AiStateStore {

  private static final String HISTORY_PREFIX = "ai:history:";
  private static final String QUOTA_PREFIX = "ai:quota:";
  private static final String INFLIGHT_PREFIX = "ai:inflight:";

  /** 上下文保留时长：一天没用就丢弃，避免长期占内存 */
  private static final long HISTORY_TTL_SECONDS = 86_400;
  /** 配额键保留两天（跨日边界读取不丢） */
  private static final long QUOTA_TTL_SECONDS = 172_800;

  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

  private final RedisFactory redis;

  public RedisAiStateStore(RedisFactory redis) {
    this.redis = redis;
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
    return send(Request.cmd(Command.INCR).arg(key))
      .compose(resp -> {
        long used = resp.toLong();
        if (used == 1) {
          return send(Request.cmd(Command.EXPIRE).arg(key).arg(QUOTA_TTL_SECONDS))
            .map(v -> used <= dailyLimit);
        }
        return Future.succeededFuture(used <= dailyLimit);
      });
  }

  @Override
  public Future<Boolean> tryAcquireStreamSlot(long userId, long ttlMs) {
    String key = INFLIGHT_PREFIX + userId;
    return send(Request.cmd(Command.SET).arg(key).arg("1").arg("NX").arg("PX").arg(ttlMs))
      .map(resp -> resp != null && "OK".equalsIgnoreCase(resp.toString()))
      .otherwise(false);
  }

  @Override
  public Future<Void> releaseStreamSlot(long userId) {
    return send(Request.cmd(Command.DEL).arg(INFLIGHT_PREFIX + userId)).mapEmpty();
  }

  private static JsonObject toJson(LlmMessage m) {
    return new JsonObject().put("role", m.role()).put("content", m.content());
  }

  private static String message(LlmMessage m) {
    return toJson(m).encode();
  }

  private Future<Response> send(Request req) {
    var conn = redis.getConnection();
    if (conn == null) {
      return Future.failedFuture("Redis 未连接");
    }
    return conn.send(req);
  }
}
