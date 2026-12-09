package com.github.moxib.pomelo.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_ANSWER;
import static com.github.moxib.pomelo.proto.stream.StreamProto.ContentKind.CONTENT_KIND_REASONING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两种协议的流式事件解析：把供应商报文归一化为 思考/正文/终态/错误。
 */
@DisplayName("流式协议解析（OpenAI 兼容 / Anthropic）")
class StreamParserTest {

  private final OpenAiStreamParser openai = new OpenAiStreamParser();
  private final AnthropicStreamParser anthropic = new AnthropicStreamParser();

  // ---------------- OpenAI 兼容 ----------------

  @Test
  @DisplayName("OpenAI：content 走正文，reasoning_content / reasoning 走思考")
  void openAiMapsContentAndReasoning() {
    StreamParser.Result answer = openai.onEvent("", """
      {"choices":[{"delta":{"content":"你好"}}]}""");
    assertEquals(1, answer.deltas().size());
    assertEquals(CONTENT_KIND_ANSWER, answer.deltas().get(0).kind());
    assertEquals("你好", answer.deltas().get(0).text());

    StreamParser.Result reasoning = openai.onEvent("", """
      {"choices":[{"delta":{"reasoning_content":"先想一下"}}]}""");
    assertEquals(CONTENT_KIND_REASONING, reasoning.deltas().get(0).kind());

    // 部分网关用 reasoning 字段名
    StreamParser.Result alias = openai.onEvent("", """
      {"choices":[{"delta":{"reasoning":"别名"}}]}""");
    assertEquals(CONTENT_KIND_REASONING, alias.deltas().get(0).kind());
    assertEquals("别名", alias.deltas().get(0).text());
  }

  @Test
  @DisplayName("OpenAI：[DONE] 收尾；首尾空 delta/usage 块不产生增量")
  void openAiDoneAndNoise() {
    assertTrue(openai.onEvent("", "[DONE]").done());
    assertTrue(openai.onEvent("", """
      {"choices":[{"delta":{"role":"assistant"}}]}""").deltas().isEmpty());
    assertTrue(openai.onEvent("", """
      {"choices":[],"usage":{"total_tokens":12}}""").deltas().isEmpty());
    // 非 JSON 行（网关 keep-alive）忽略而不是中断
    assertTrue(openai.onEvent("", "ping").deltas().isEmpty());
    assertNull(openai.onEvent("", "ping").error());
  }

  @Test
  @DisplayName("OpenAI：finish_reason=stop 收尾，length/content_filter 标记截断")
  void openAiFinishReasons() {
    assertTrue(openai.onEvent("", """
      {"choices":[{"delta":{},"finish_reason":"stop"}]}""").done());
    StreamParser.Result length = openai.onEvent("", """
      {"choices":[{"delta":{},"finish_reason":"length"}]}""");
    assertTrue(length.truncated());
    assertEquals("finish_reason=length", length.error());
    assertTrue(openai.onEvent("", """
      {"choices":[{"delta":{},"finish_reason":"content_filter"}]}""").truncated());
  }

  @Test
  @DisplayName("OpenAI：error 对象转成错误信息")
  void openAiErrorBody() {
    StreamParser.Result r = openai.onEvent("", """
      {"error":{"message":"rate limited","type":"rate_limit"}}""");
    assertEquals("rate limited", r.error());
  }

  // ---------------- Anthropic ----------------

  @Test
  @DisplayName("Anthropic：text_delta 走正文，thinking_delta 走思考")
  void anthropicMapsDeltaTypes() {
    StreamParser.Result text = anthropic.onEvent("content_block_delta", """
      {"type":"content_block_delta","delta":{"type":"text_delta","text":"回答"}}""");
    assertEquals(CONTENT_KIND_ANSWER, text.deltas().get(0).kind());
    assertEquals("回答", text.deltas().get(0).text());

    StreamParser.Result thinking = anthropic.onEvent("content_block_delta", """
      {"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"推理"}}""");
    assertEquals(CONTENT_KIND_REASONING, thinking.deltas().get(0).kind());
    assertEquals("推理", thinking.deltas().get(0).text());
  }

  @Test
  @DisplayName("Anthropic：message_stop 收尾；工具调用/签名增量不展示；其余事件跳过")
  void anthropicLifecycle() {
    assertTrue(anthropic.onEvent("message_stop", """
      {"type":"message_stop"}""").done());
    assertTrue(anthropic.onEvent("content_block_delta", """
      {"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"{"}}""")
      .deltas().isEmpty());
    assertTrue(anthropic.onEvent("content_block_delta", """
      {"type":"content_block_delta","delta":{"type":"signature_delta","signature":"abc"}}""")
      .deltas().isEmpty());
    assertTrue(anthropic.onEvent("message_start", """
      {"type":"message_start","message":{"id":"msg_1"}}""").deltas().isEmpty());
    assertTrue(anthropic.onEvent("ping", """
      {"type":"ping"}""").deltas().isEmpty());
  }

  @Test
  @DisplayName("Anthropic：message_delta 的 stop_reason=max_tokens 标记截断")
  void anthropicTruncation() {
    StreamParser.Result truncated = anthropic.onEvent("message_delta", """
      {"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""");
    assertTrue(truncated.truncated());
    assertEquals("stop_reason=max_tokens", truncated.error());
    assertTrue(anthropic.onEvent("message_delta", """
      {"type":"message_delta","delta":{"stop_reason":"end_turn"}}""").done());
  }

  @Test
  @DisplayName("Anthropic：error 事件带出错误体；缺 event 行时以 data.type 为准")
  void anthropicErrorAndMissingEventLine() {
    StreamParser.Result err = anthropic.onEvent("error", """
      {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""");
    assertEquals("Overloaded", err.error());

    StreamParser.Result noEventLine = anthropic.onEvent("", """
      {"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}""");
    assertEquals("ok", noEventLine.deltas().get(0).text());
  }

  @Test
  @DisplayName("协议常量与 proto 枚举一致（0=正文 1=思考）")
  void kindValuesMatchProto() {
    assertEquals(0, CONTENT_KIND_ANSWER.getNumber());
    assertEquals(1, CONTENT_KIND_REASONING.getNumber());
    assertEquals(StreamProto.ContentKind.CONTENT_KIND_ANSWER, CONTENT_KIND_ANSWER);
  }
}
