package com.github.moxib.pomelo.llm;

import io.vertx.core.Vertx;

/**
 * 按协议格式创建 {@link LlmClient}（供应商无关）：
 * openai = OpenAI 兼容 /chat/completions，anthropic = Messages /messages，
 * echo = 内置假流式（本地验收）。bot 进程与服务端代答共用同一工厂，
 * 保证两条路径的协议行为完全一致。
 */
public final class LlmClientFactory {

  /** 接入参数（从配置装配，各服务各自映射到自己的 key 前缀） */
  public record Settings(
    String format,
    String baseUrl,
    String apiKey,
    String model,
    String systemPrompt,
    int maxTokens,
    String anthropicVersion
  ) {
  }

  private LlmClientFactory() {
  }

  public static LlmClient create(Vertx vertx, Settings settings) {
    return switch (settings.format()) {
      case "echo" -> new EchoLlmClient(vertx);
      case "openai" -> new OpenAiCompatibleClient(vertx, settings.baseUrl(), settings.apiKey(),
        settings.model(), settings.systemPrompt());
      case "anthropic" -> new AnthropicClient(vertx, settings.baseUrl(), settings.apiKey(),
        settings.model(), settings.systemPrompt(), settings.maxTokens(), settings.anthropicVersion());
      default -> throw new IllegalStateException("未知 ai.format: " + settings.format());
    };
  }
}
