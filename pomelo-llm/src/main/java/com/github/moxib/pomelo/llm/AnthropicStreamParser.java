package com.github.moxib.pomelo.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.json.JsonObject;

/**
 * Anthropic Messages API 流式协议解析（/v1/messages + SSE 命名事件）。
 * <p>
 * 增量只出现在 {@code content_block_delta}：{@code text_delta.text} 为正文，
 * {@code thinking_delta.thinking} 为扩展思考；{@code message_stop} 收尾，
 * {@code error} 事件携带错误体。其余事件（message_start/content_block_start/stop/
 * message_delta/ping）不含可展示增量，直接跳过。
 */
public final class AnthropicStreamParser implements StreamParser {

  @Override
  public Result onEvent(String event, String data) {
    JsonObject json;
    try {
      json = new JsonObject(data.trim());
    } catch (RuntimeException e) {
      return Result.empty();
    }
    // data.type 与 event 行同义，以 data.type 为准（部分网关不带 event 行）
    String type = json.getString("type", event);
    if (type == null) {
      return Result.empty();
    }
    switch (type) {
      case "content_block_delta": {
        JsonObject delta = json.getJsonObject("delta");
        if (delta == null) {
          return Result.empty();
        }
        String deltaType = delta.getString("type", "");
        return switch (deltaType) {
          case "thinking_delta" -> Result.of(StreamProto.ContentKind.CONTENT_KIND_REASONING,
            delta.getString("thinking"));
          case "text_delta" -> Result.of(StreamProto.ContentKind.CONTENT_KIND_ANSWER,
            delta.getString("text"));
          // input_json_delta / signature_delta 等（工具调用、思考签名）不对用户展示
          default -> Result.empty();
        };
      }
      case "message_delta": {
        JsonObject delta = json.getJsonObject("delta");
        String stopReason = delta == null ? null : delta.getString("stop_reason");
        if (stopReason == null) {
          return Result.empty();
        }
        return switch (stopReason) {
          case "end_turn", "stop_sequence" -> Result.finished();
          case "max_tokens", "refusal", "tool_use" -> Result.truncated("stop_reason=" + stopReason);
          default -> Result.empty();
        };
      }
      case "message_stop":
        return Result.finished();
      case "error": {
        JsonObject error = json.getJsonObject("error");
        String message = error == null ? json.encode() : error.getString("message", error.encode());
        return Result.error(message);
      }
      default:
        return Result.empty();
    }
  }
}
