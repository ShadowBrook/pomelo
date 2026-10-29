package com.github.moxib.pomelo.ai.llm;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.Map;

/**
 * Anthropic Messages API 客户端（/messages + x-api-key 鉴权 + 命名事件 SSE）。
 * 适用于 Claude 系模型；扩展思考由 thinking_delta 事件承载。
 * system 是顶层参数（不在 messages 里），max_tokens 必填。
 */
public final class AnthropicClient extends AbstractSseChatClient {

  private final int maxTokens;
  private final String anthropicVersion;

  public AnthropicClient(Vertx vertx, String baseUrl, String apiKey, String model,
                         String systemPrompt, int maxTokens, String anthropicVersion) {
    super(vertx, baseUrl, apiKey, model, systemPrompt);
    this.maxTokens = maxTokens;
    this.anthropicVersion = anthropicVersion;
  }

  @Override
  protected String endpointPath() {
    return "/messages";
  }

  @Override
  protected JsonObject requestBody(String userText) {
    JsonObject body = new JsonObject()
      .put("model", model)
      .put("max_tokens", maxTokens)
      .put("stream", true)
      .put("messages", new JsonArray()
        .add(new JsonObject().put("role", "user").put("content", userText)));
    if (systemPrompt != null && !systemPrompt.isEmpty()) {
      body.put("system", systemPrompt);
    }
    return body;
  }

  @Override
  protected Map<String, String> requestHeaders() {
    return Map.of(
      "x-api-key", apiKey,
      "anthropic-version", anthropicVersion);
  }

  @Override
  protected StreamParser parser() {
    return new AnthropicStreamParser();
  }
}
