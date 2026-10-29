package com.github.moxib.pomelo.logic.infrastructure;

import com.github.moxib.pomelo.llm.LlmMessage;
import io.vertx.core.Future;

import java.util.List;

/**
 * 服务端 AI 代答的运行态（Redis）：
 * <ul>
 *   <li>多轮上下文：ai:history:{userId}（List，TTL 1 天，按轮裁剪）</li>
 *   <li>日配额：ai:quota:{userId}:{yyyyMMdd}（计数，TTL 2 天；服务端 key 计费，必须兜底）</li>
 *   <li>单流占位：ai:inflight:{userId}（SET NX PX，防同一用户并发多条流互相打乱）</li>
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

  /** 占用该用户的单流槽位（TTL 自动释放，防异常退出后永久占用） */
  Future<Boolean> tryAcquireStreamSlot(long userId, long ttlMs);

  /** 释放单流槽位 */
  Future<Void> releaseStreamSlot(long userId);
}
