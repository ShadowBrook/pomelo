package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.ai.llm.LlmMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每用户多轮上下文：按轮上限淘汰最旧、用户间隔离、空回复不入档。
 */
@DisplayName("ChatMemory 多轮上下文")
class ChatMemoryTest {

  @Test
  @DisplayName("记录问答对；历史按旧→新返回 user/assistant 交替")
  void recordsTurnsInOrder() {
    ChatMemory memory = new ChatMemory(3);
    memory.record(1L, "问一", "答一");
    memory.record(1L, "问二", "答二");

    List<LlmMessage> history = memory.history(1L);
    assertEquals(4, history.size());
    assertEquals("user", history.get(0).role());
    assertEquals("问一", history.get(0).content());
    assertEquals("assistant", history.get(1).role());
    assertEquals("答二", history.get(3).content());
  }

  @Test
  @DisplayName("超过 maxTurns 轮淘汰最旧的一轮（按整轮淘汰，不切断问答对）")
  void evictsOldestTurn() {
    ChatMemory memory = new ChatMemory(2);
    memory.record(1L, "问一", "答一");
    memory.record(1L, "问二", "答二");
    memory.record(1L, "问三", "答三");

    List<LlmMessage> history = memory.history(1L);
    assertEquals(4, history.size(), "保留最近 2 轮");
    assertEquals("问二", history.get(0).content(), "最旧一轮被淘汰");
    assertEquals("答三", history.get(3).content());
  }

  @Test
  @DisplayName("用户间上下文隔离；maxTurns=0 时完全不记（关闭记忆）")
  void isolatesUsersAndSupportsDisabled() {
    ChatMemory memory = new ChatMemory(5);
    memory.record(1L, "a问", "a答");
    assertTrue(memory.history(2L).isEmpty(), "其他用户无历史");

    ChatMemory disabled = new ChatMemory(0);
    disabled.record(1L, "问", "答");
    assertTrue(disabled.history(1L).isEmpty());
  }

  @Test
  @DisplayName("空回复不记录（纯思考/中断的回合不污染上下文）")
  void skipsEmptyAnswer() {
    ChatMemory memory = new ChatMemory(3);
    memory.record(1L, "问", "");
    memory.record(1L, "问", null);
    assertTrue(memory.history(1L).isEmpty());
  }

  @Test
  @DisplayName("history 返回副本：调用方改动不影响内部状态")
  void historyIsSnapshot() {
    ChatMemory memory = new ChatMemory(3);
    memory.record(1L, "问", "答");
    List<LlmMessage> snapshot = memory.history(1L);
    snapshot.clear();
    assertEquals(2, memory.history(1L).size());
  }
}
