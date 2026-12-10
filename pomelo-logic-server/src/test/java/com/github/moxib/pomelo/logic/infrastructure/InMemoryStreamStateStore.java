package com.github.moxib.pomelo.logic.infrastructure;

import com.github.moxib.pomelo.logic.model.StreamExpectation;
import io.vertx.core.Future;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存实现的流式回复运行态存储（单元测试用），语义与 RedisStreamStateStore 一致。
 */
public class InMemoryStreamStateStore implements StreamStateStore {

  private static final class Entry {
    final long botId;
    final long recipientId;
    long bytes;
    long expireAtMs;
    String owner;

    Entry(long botId, long recipientId) {
      this.botId = botId;
      this.recipientId = recipientId;
      this.owner = "";
    }
  }

  private final Map<Long, Entry> streams = new ConcurrentHashMap<>();

  @Override
  public Future<Void> register(long streamId, long botId, long recipientId, long ttlMs) {
    Entry entry = new Entry(botId, recipientId);
    entry.expireAtMs = System.currentTimeMillis() + ttlMs;
    streams.put(streamId, entry);
    return Future.succeededFuture();
  }

  @Override
  public Future<StreamExpectation> get(long streamId) {
    Entry entry = live(streamId);
    return Future.succeededFuture(
      entry == null ? null : new StreamExpectation(streamId, entry.botId, entry.recipientId));
  }

  @Override
  public Future<ClaimResult> tryClaim(long streamId, String owner) {
    Entry entry = live(streamId);
    if (entry == null) {
      return Future.succeededFuture(ClaimResult.NOT_FOUND);
    }
    synchronized (entry) {
      if (entry.owner == null || entry.owner.isEmpty() || entry.owner.equals(owner)) {
        entry.owner = owner;
        return Future.succeededFuture(ClaimResult.CLAIMED);
      }
      return Future.succeededFuture(ClaimResult.CONFLICT);
    }
  }

  @Override
  public Future<Long> addBytes(long streamId, int bytes, long ttlMs) {
    Entry entry = live(streamId);
    if (entry == null) {
      return Future.succeededFuture(-1L);
    }
    entry.bytes += bytes;
    entry.expireAtMs = System.currentTimeMillis() + ttlMs;
    return Future.succeededFuture(entry.bytes);
  }

  @Override
  public Future<Void> clear(long streamId) {
    streams.remove(streamId);
    return Future.succeededFuture();
  }

  private Entry live(long streamId) {
    Entry entry = streams.get(streamId);
    if (entry == null || entry.expireAtMs <= System.currentTimeMillis()) {
      return null;
    }
    return entry;
  }
}
