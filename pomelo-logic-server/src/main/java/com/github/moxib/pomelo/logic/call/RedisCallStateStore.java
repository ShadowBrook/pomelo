package com.github.moxib.pomelo.logic.call;

import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.logic.model.CallSession;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;

import java.util.ArrayList;
import java.util.List;

/**
 * Redis 实现的通话运行态存储。
 * 键：call:busy:{userId}（占位）、call:session:{callId}（会话 JSON）、call:room:{room}（webhook 反查）、
 * call:deadlines（ZSET，跨节点超时兜底）。
 */
public class RedisCallStateStore implements CallStateStore {

  private static final String DEADLINES_KEY = "call:deadlines";

  // 原子版本 CAS：仅当当前会话存在且 version == expectedVersion 时覆盖
  private static final String CAS_SESSION_LUA = """
    local cur = redis.call('GET', KEYS[1])
    if not cur then
      return 0
    end
    local obj = cjson.decode(cur)
    local ver = obj['version'] or 0
    if tonumber(ver) ~= tonumber(ARGV[1]) then
      return 0
    end
    redis.call('SET', KEYS[1], ARGV[2], 'PX', tonumber(ARGV[3]))
    return 1
    """;

  // 原子拉取并弹出到期条目，避免多节点重复触发同一超时收尾
  private static final String POLL_DEADLINES_LUA = """
    local items = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
    if #items > 0 then
      redis.call('ZREM', KEYS[1], unpack(items))
    end
    return items
    """;

  // 同一 callId 先覆盖登记（如从 ring timeout 切换到 maxDuration timeout），使用 hash 记录当前 member
  private static final String DEADLINE_META_PREFIX = "call:dlmeta:";

  private static final String SCHEDULE_DEADLINE_LUA = """
    local old = redis.call('GET', KEYS[2])
    if old then
      redis.call('ZREM', KEYS[1], old)
    end
    redis.call('ZADD', KEYS[1], tonumber(ARGV[1]), ARGV[2])
    redis.call('SET', KEYS[2], ARGV[2], 'PX', tonumber(ARGV[3]))
    return 1
    """;

  private static final String CLEAR_DEADLINE_LUA = """
    local old = redis.call('GET', KEYS[2])
    if old then
      redis.call('ZREM', KEYS[1], old)
      redis.call('DEL', KEYS[2])
    end
    return 1
    """;

  private final RedisFactory redis;

  public RedisCallStateStore(RedisFactory redis) {
    this.redis = redis;
  }

  @Override
  public Future<Boolean> tryMarkBusy(long userId, String callId, long ttlMs) {
    return send(Request.cmd(Command.SET)
      .arg("call:busy:" + userId).arg(callId).arg("NX").arg("PX").arg(ttlMs))
      .map(resp -> resp != null && "OK".equalsIgnoreCase(resp.toString()));
  }

  @Override
  public Future<Void> clearBusy(long userId) {
    return send(Request.cmd(Command.DEL).arg("call:busy:" + userId)).mapEmpty();
  }

  @Override
  public Future<String> getActiveCall(long userId) {
    return send(Request.cmd(Command.GET).arg("call:busy:" + userId))
      .map(resp -> resp == null ? null : resp.toString());
  }

  @Override
  public Future<Void> saveSession(CallSession session, long ttlMs) {
    return send(Request.cmd(Command.SET)
      .arg("call:session:" + session.callId).arg(session.toJson().encode()).arg("PX").arg(ttlMs))
      .mapEmpty();
  }

  @Override
  public Future<Boolean> compareAndSaveSession(CallSession session, long expectedVersion, long ttlMs) {
    return send(Request.cmd(Command.EVAL)
      .arg(CAS_SESSION_LUA)
      .arg("1")
      .arg("call:session:" + session.callId)
      .arg(Long.toString(expectedVersion))
      .arg(session.toJson().encode())
      .arg(Long.toString(ttlMs)))
      .map(resp -> resp != null && resp.toLong() == 1L);
  }

  @Override
  public Future<CallSession> getSession(String callId) {
    return send(Request.cmd(Command.GET).arg("call:session:" + callId))
      .map(resp -> resp == null ? null : CallSession.fromJson(new JsonObject(resp.toString())));
  }

  @Override
  public Future<Boolean> deleteSession(String callId) {
    return send(Request.cmd(Command.DEL).arg("call:session:" + callId))
      .map(resp -> resp != null && resp.toLong() > 0L);
  }

  @Override
  public Future<Void> bindRoom(String room, String callId, long ttlMs) {
    return send(Request.cmd(Command.SET)
      .arg("call:room:" + room).arg(callId).arg("PX").arg(ttlMs)).mapEmpty();
  }

  @Override
  public Future<String> resolveRoom(String room) {
    return send(Request.cmd(Command.GET).arg("call:room:" + room))
      .map(resp -> resp == null ? null : resp.toString());
  }

  @Override
  public Future<Void> scheduleDeadline(String callId, int reason, long deadlineEpochMs) {
    String member = callId + ":" + reason;
    long ttlMs = Math.max(60_000L, deadlineEpochMs - System.currentTimeMillis() + 300_000L);
    return send(Request.cmd(Command.EVAL)
      .arg(SCHEDULE_DEADLINE_LUA)
      .arg("2")
      .arg(DEADLINES_KEY)
      .arg(DEADLINE_META_PREFIX + callId)
      .arg(Long.toString(deadlineEpochMs))
      .arg(member)
      .arg(Long.toString(ttlMs)))
      .mapEmpty();
  }

  @Override
  public Future<Void> clearDeadline(String callId) {
    return send(Request.cmd(Command.EVAL)
      .arg(CLEAR_DEADLINE_LUA)
      .arg("2")
      .arg(DEADLINES_KEY)
      .arg(DEADLINE_META_PREFIX + callId))
      .mapEmpty();
  }

  @Override
  public Future<List<String>> pollDueDeadlines(long nowEpochMs, int limit) {
    return send(Request.cmd(Command.EVAL)
      .arg(POLL_DEADLINES_LUA)
      .arg("1")
      .arg(DEADLINES_KEY)
      .arg(Long.toString(nowEpochMs))
      .arg(Integer.toString(limit)))
      .map(resp -> {
        List<String> out = new ArrayList<>();
        if (resp != null) {
          for (Response item : resp) {
            if (item != null) {
              out.add(item.toString());
            }
          }
        }
        return out;
      });
  }

  private Future<Response> send(Request req) {
    return redis.send(req);
  }
}
