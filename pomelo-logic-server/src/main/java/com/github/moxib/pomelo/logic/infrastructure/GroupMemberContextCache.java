package com.github.moxib.pomelo.logic.infrastructure;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.vertx.core.Future;
import io.vertx.core.Vertx;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 群成员上下文与成员 ID 列表缓存——对 {@link GroupRepository#getGroupMemberContext(long, long)}
 * 及 {@link GroupRepository#findMemberIds(long)} 的结果做 Caffeine 本地缓存。
 *
 */
public class GroupMemberContextCache {

  private final AsyncCache<GroupMemberCacheKey, GroupMemberContext> cache;
  private final BiFunction<GroupMemberCacheKey, Executor, CompletableFuture<GroupMemberContext>> loader;

  private final AsyncCache<Long, List<Long>> memberIdsCache;
  private final BiFunction<Long, Executor, CompletableFuture<List<Long>>> memberIdsLoader;

  public GroupMemberContextCache(Vertx vertx, GroupRepository groupRepo) {
    Executor vertxExec = cmd -> vertx.runOnContext(v -> cmd.run());

    this.loader = (key, exec) ->
      CompletableFuture.supplyAsync(() ->
        groupRepo.getGroupMemberContext(key.groupId(), key.userId())
          .toCompletionStage(), exec)
        .thenComposeAsync(Function.identity(), exec);

    this.cache = Caffeine.newBuilder()
      .expireAfterWrite(5, TimeUnit.SECONDS)
      .maximumSize(10_000)
      .recordStats()
      .executor(vertxExec)
      .buildAsync();

    this.memberIdsLoader = (groupId, exec) ->
      CompletableFuture.supplyAsync(() ->
        groupRepo.findMemberIds(groupId).toCompletionStage(), exec)
        .thenComposeAsync(Function.identity(), exec);

    this.memberIdsCache = Caffeine.newBuilder()
      .expireAfterWrite(5, TimeUnit.SECONDS)
      .maximumSize(10_000)
      .recordStats()
      .executor(vertxExec)
      .buildAsync();
  }

  /**
   * 获取群成员上下文，缓存命中直接返回，未命中通过 loader 自动加载。
   */
  public Future<GroupMemberContext> get(long groupId, long userId) {
    return Future.fromCompletionStage(
      cache.get(new GroupMemberCacheKey(groupId, userId), loader));
  }

  /**
   * 获取群成员 ID 列表，缓存命中直接返回，未命中通过 loader 自动加载。
   */
  public Future<List<Long>> getMemberIds(long groupId) {
    return Future.fromCompletionStage(
      memberIdsCache.get(groupId, memberIdsLoader));
  }

  /**
   * 失效指定成员在某群的上下文缓存（踢出/退群/禁言/解禁时调用）。
   */
  public void invalidateMember(long groupId, long userId) {
    cache.synchronous().invalidate(new GroupMemberCacheKey(groupId, userId));
    memberIdsCache.synchronous().invalidate(groupId);
  }

  /**
   * 失效整群缓存（解散/更新群名时调用）。
   */
  public void invalidateGroup(long groupId) {
    memberIdsCache.synchronous().invalidate(groupId);
    cache.asMap().keySet().removeIf(k -> k.groupId() == groupId);
  }
}
