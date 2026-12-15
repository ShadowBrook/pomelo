package com.github.moxib.pomelo.logic.ai;

import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.logic.model.StreamExpectation;
import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;

/**
 * Redis 实现的流式回复运行态存储。
 * 键：stream:expect:{streamId}（Hash：bot / recipient / bytes，TTL 由 register/addBytes 续期）。
 * addBytes 用 Lua 保证「存在性判定 + 累计 + 续期」原子：登记过期后继续上行不会
 * 以 {bytes:n} 形态凭空造出孤儿键。
 */
public class RedisStreamStateStore implements StreamStateStore {

  static final String KEY_PREFIX = "stream:expect:";

  // 登记缺失（TTL 过期/未登记）返回 -1，否则累计 bytes 并续期
  private static final String ADD_BYTES_LUA = """
    if redis.call('HEXISTS', KEYS[1], 'bot') == 0 then
      return -1
    end
    local total = redis.call('HINCRBY', KEYS[1], 'bytes', ARGV[1])
    redis.call('PEXPIRE', KEYS[1], ARGV[2])
    return total
    """;

  // 原子认领流归属：0=不存在，1=认领成功（含重入），-1=已被另一方认领
  private static final String CLAIM_OWNER_LUA = """
    if redis.call('HEXISTS', KEYS[1], 'bot') == 0 then
      return 0
    end
    local cur = redis.call('HGET', KEYS[1], 'owner')
    if not cur or cur == '' or cur == ARGV[1] then
      redis.call('HSET', KEYS[1], 'owner', ARGV[1])
      return 1
    end
    return -1
    """;

  private final RedisFactory redis;

  public RedisStreamStateStore(RedisFactory redis) {
    this.redis = redis;
  }

  @Override
  public Future<Void> register(long streamId, long botId, long recipientId, long ttlMs) {
    return send(Request.cmd(Command.HSET).arg(key(streamId))
        .arg("bot").arg(Long.toString(botId))
        .arg("recipient").arg(Long.toString(recipientId))
        .arg("bytes").arg("0")
        .arg("owner").arg("")
        .arg("PX").arg(ttlMs))
      .mapEmpty();
  }

  @Override
  public Future<StreamExpectation> get(long streamId) {
    return send(Request.cmd(Command.HMGET).arg(key(streamId)).arg("bot").arg("recipient"))
      .map(resp -> {
        if (resp == null || resp.size() < 2) {
          return null;
        }
        // Vert.x 5 redis client 对 nil 回复（键/域缺失）以 Java null 表示
        Response bot = resp.get(0);
        Response recipient = resp.get(1);
        if (bot == null || recipient == null) {
          return null;
        }
        return new StreamExpectation(streamId, bot.toLong(), recipient.toLong());
      });
  }

  @Override
  public Future<ClaimResult> tryClaim(long streamId, String owner) {
    return send(Request.cmd(Command.EVAL).arg(CLAIM_OWNER_LUA).arg("1")
        .arg(key(streamId)).arg(owner))
      .map(resp -> {
        long code = resp == null ? 0L : resp.toLong();
        if (code == 1L) {
          return ClaimResult.CLAIMED;
        }
        if (code == -1L) {
          return ClaimResult.CONFLICT;
        }
        return ClaimResult.NOT_FOUND;
      });
  }

  @Override
  public Future<Long> addBytes(long streamId, int bytes, long ttlMs) {
    return send(Request.cmd(Command.EVAL).arg(ADD_BYTES_LUA).arg("1")
        .arg(key(streamId)).arg(Integer.toString(bytes)).arg(Long.toString(ttlMs)))
      .map(resp -> resp == null ? -1L : resp.toLong());
  }

  @Override
  public Future<Void> clear(long streamId) {
    return send(Request.cmd(Command.DEL).arg(key(streamId))).mapEmpty();
  }

  private static String key(long streamId) {
    return KEY_PREFIX + streamId;
  }

  private Future<Response> send(Request req) {
    var conn = redis.getConnection();
    if (conn == null) {
      return Future.failedFuture("Redis 未连接");
    }
    return conn.send(req);
  }
}
