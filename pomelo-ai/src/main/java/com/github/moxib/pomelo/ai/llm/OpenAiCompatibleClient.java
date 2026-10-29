package com.github.moxib.pomelo.ai.llm;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容格式客户端（/chat/completions + Bearer 鉴权 + SSE delta）。
 * 适用于 DeepSeek、GLM、Moonshot/Kimi、通义等遵循该协议的供应商——
 * 换供应商只改 ai.baseUrl / ai.model / ai.apiKey，不动代码。
 */
public final class OpenAiCompatibleClient extends AbstractSseChatClient {

  public OpenAiCompatibleClient(Vertx vertx, String baseUrl, String apiKey,
                                String model, String systemPrompt) {
    super(vertx, baseUrl, apiKey, model, systemPrompt);
  }

  @Override
  protected String endpointPath() {
    return "/chat/completions";
  }

  @Override
  protected JsonObject requestBody(List<LlmMessage> history, String userText) {
    JsonArray messages = new JsonArray();
    if (systemPrompt != null && !systemPrompt.isEmpty()) {
      messages.add(new JsonObject().put("role", "system").put("content", systemPrompt));
    }
    for (LlmMessage m : history) {
      messages.add(new JsonObject().put("role", m.role()).put("content", m.content()));
    }
    messages.add(new JsonObject().put("role", "user").put("content", userText));
    return new JsonObject()
      .put("model", model)
      .put("stream", true)
      .put("messages", messages);
  }

  @Override
  protected Map<String, String> requestHeaders() {
    return Map.of("Authorization", "Bearer " + apiKey);
  }

  @Override
  protected StreamParser parser() {
    return new OpenAiStreamParser();
  }
}
