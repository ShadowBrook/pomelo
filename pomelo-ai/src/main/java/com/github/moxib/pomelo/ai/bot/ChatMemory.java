package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.ai.llm.LlmMessage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每用户的多轮上下文（进程内存，重启即弃——bot 是可重启的宠物进程，
 * 冷启动后从无上下文开始，避免把过期内容当事实）。
 * <p>
 * 只保留最近 maxTurns 轮（一轮＝一条用户消息＋一条助手回复），
 * 超限淘汰最旧的一轮。仅在生成正常完成时记录：中断/出错的回复不写回，
 * 免得半截答案污染后续对话。
 */
public final class ChatMemory {

  private final int maxTurns;
  private final Map<Long, Deque<LlmMessage>> byUser = new ConcurrentHashMap<>();

  public ChatMemory(int maxTurns) {
    this.maxTurns = Math.max(0, maxTurns);
  }

  /** 历史快照（可直接并进请求 messages；返回副本，调用方可随意持有） */
  public List<LlmMessage> history(long userId) {
    if (maxTurns == 0) {
      return List.of();
    }
    Deque<LlmMessage> deque = byUser.get(userId);
    if (deque == null) {
      return List.of();
    }
    synchronized (deque) {
      return new ArrayList<>(deque);
    }
  }

  /** 记录一轮完整的问答（生成中断时不调用） */
  public void record(long userId, String userText, String assistantText) {
    if (maxTurns == 0 || assistantText == null || assistantText.isEmpty()) {
      return;
    }
    Deque<LlmMessage> deque = byUser.computeIfAbsent(userId, k -> new ArrayDeque<>());
    synchronized (deque) {
      deque.addLast(LlmMessage.user(userText));
      deque.addLast(LlmMessage.assistant(assistantText));
      while (deque.size() > maxTurns * 2) {
        deque.removeFirst();
      }
    }
  }

  /** 清空某用户上下文（观测/管理用） */
  public void clear(long userId) {
    byUser.remove(userId);
  }
}
