package com.github.moxib.pomelo.llm;

/**
 * 一轮对话消息（协议无关）：role 取 user / assistant。
 * 由 {@link ChatMemory} 维护，客户端按各自协议映射。
 */
public record LlmMessage(String role, String content) {

  public static LlmMessage user(String content) {
    return new LlmMessage("user", content);
  }

  public static LlmMessage assistant(String content) {
    return new LlmMessage("assistant", content);
  }
}
