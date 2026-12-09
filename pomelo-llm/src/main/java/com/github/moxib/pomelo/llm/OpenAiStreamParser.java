package com.github.moxib.pomelo.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.List;

/**
 * OpenAI 兼容流式协议解析（/chat/completions + SSE）：
 * DeepSeek、GLM（open.bigmodel.cn/api/paas/v4）、Moonshot/Kimi、通义、OpenAI 等
 * 都遵循同一 delta 结构，供应商差异只在 baseUrl/model。
 * <p>
 * 正文取 {@code choices[0].delta.content}；思考取 {@code reasoning_content}
 *（DeepSeek R1 / GLM 思考模型）或 {@code reasoning}（部分网关的别名）。
 * 结束标记为 {@code data: [DONE]}。
 */
public final class OpenAiStreamParser implements StreamParser {

  private static final String DONE = "[DONE]";

  @Override
  public Result onEvent(String event, String data) {
    String payload = data.trim();
    if (payload.isEmpty()) {
      return Result.empty();
    }
    if (DONE.equals(payload)) {
      return Result.finished();
    }
    JsonObject json;
    try {
      json = new JsonObject(payload);
    } catch (RuntimeException e) {
      // 非 JSON 行（部分网关的 keep-alive/自定义事件）：忽略而非中断整条流
      return Result.empty();
    }
    JsonObject error = json.getJsonObject("error");
    if (error != null) {
      String message = error.getString("message", error.toString());
      return Result.error(message);
    }
    JsonArray choices = json.getJsonArray("choices");
    if (choices == null || choices.isEmpty()) {
      return Result.empty();
    }
    JsonObject choice = choices.getJsonObject(0);
    if (choice == null) {
      return Result.empty();
    }
    JsonObject delta = choice.getJsonObject("delta");
    List<Delta> deltas = List.of();
    if (delta != null) {
      String reasoning = firstNonEmpty(delta.getString("reasoning_content"), delta.getString("reasoning"));
      if (reasoning != null && !reasoning.isEmpty()) {
        deltas = List.of(new Delta(StreamProto.ContentKind.CONTENT_KIND_REASONING, reasoning));
      } else {
        String content = delta.getString("content");
        if (content != null && !content.isEmpty()) {
          deltas = List.of(new Delta(StreamProto.ContentKind.CONTENT_KIND_ANSWER, content));
        }
      }
    }
    String finishReason = choice.getString("finish_reason");
    if (finishReason == null) {
      return new Result(deltas, false, false, null);
    }
    return switch (finishReason) {
      case "stop", "end_turn", "stop_sequence" -> new Result(deltas, true, false, null);
      case "length", "content_filter" -> new Result(deltas, false, true, "finish_reason=" + finishReason);
      default -> new Result(deltas, false, false, null);
    };
  }

  private static String firstNonEmpty(String a, String b) {
    return a != null && !a.isEmpty() ? a : b;
  }
}
