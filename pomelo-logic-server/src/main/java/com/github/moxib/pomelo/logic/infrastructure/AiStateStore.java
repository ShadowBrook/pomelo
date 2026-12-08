package com.github.moxib.pomelo.logic.infrastructure;

import com.github.moxib.pomelo.llm.LlmMessage;
import io.vertx.core.Future;

import java.util.List;

/**
 * 服务端 AI 代答的运行态（Redis）：
 * <ul>
 *   <li>多轮上下文：ai:history:{userId}（List，TTL 1 天，按轮裁剪）</li>
 *   <li>日配额：ai:quota:{userId}:{yyyyMMdd}（计数，TTL 2 天；服务端 key 计费，必须兜底）</li>
 *   <li>单流占位：ai:inflight:{userId}（SET NX PX，值为持有者令牌；防同一用户并发多条流互相打乱）</li>
 * </ul>
 * 放 Redis 而非进程内：logic-server 多实例部署时上下文/配额必须跨实例一致。
 */
public interface AiStateStore {

  /** 读取最近上下文（旧→新，最多 maxTurns 轮 = 2×maxTurns 条） */
  Future<List<LlmMessage>> history(long userId, int maxTurns);

  /** 记录一轮完整问答并按轮裁剪 */
  Future<Void> appendHistory(long userId, String userText, String answer, int maxTurns);

  /** 占用一次当日额度；超限返回 false（dailyLimit<=0 表示不限） */
  Future<Boolean> tryAcquireDailyQuota(long userId, int dailyLimit);

  /**
   * 占用该用户的单流槽位；成功返回本次持有的令牌，已被占用返回 null。
   * TTL 只是进程异常退出后的兜底，正常路径必须由持有者释放。
   */
  Future<String> tryAcquireStreamSlot(long userId, long ttlMs);

  /**
   * 释放单流槽位，仅当令牌与当前持有者一致时才删除。
   * 本流的锁过期后槽位可能已被别的流接管，无条件的删除会把新持有者的锁一并清掉。
   */
  Future<Void> releaseStreamSlot(long userId, String token);
}
