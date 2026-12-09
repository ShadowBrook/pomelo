package com.github.moxib.pomelo.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 客户端与协议栈的端到端接线：本地起 HTTP 服务模拟供应商，
 * 校验鉴权头/请求体/流式解析/终态唯一，覆盖 OpenAI 兼容与 Anthropic 两条通路。
 */
@DisplayName("流式客户端接线（本地模拟供应商）")
class ChatClientTest {

  private Vertx vertx;
  private HttpServer server;
  private final Map<String, String> receivedHeaders = new ConcurrentHashMap<>();
  private final AtomicReference<JsonObject> receivedBody = new AtomicReference<>();
  private volatile int status = 200;
  private volatile String sseBody = "";

  @BeforeEach
  void setUp() throws Exception {
    vertx = Vertx.vertx();
    server = vertx.createHttpServer().requestHandler(req ->
      req.body().onSuccess(buf -> {
        receivedHeaders.clear();
        req.headers().forEach(e -> receivedHeaders.put(e.getKey().toLowerCase(), e.getValue()));
        receivedBody.set(buf.toJsonObject());
        req.response().setStatusCode(status)
          .putHeader("Content-Type", "text/event-stream")
          .end(sseBody);
      }));
    CountDownLatch latch = new CountDownLatch(1);
    server.listen(0, "127.0.0.1").onComplete(ar -> latch.countDown());
    assertTrue(latch.await(10, TimeUnit.SECONDS), "模拟服务应启动");
  }

  @AfterEach
  void tearDown() throws Exception {
    CountDownLatch serverClose = new CountDownLatch(1);
    server.close().onComplete(ar -> serverClose.countDown());
    serverClose.await(5, TimeUnit.SECONDS);
    CountDownLatch vertxClose = new CountDownLatch(1);
    vertx.close().onComplete(ar -> vertxClose.countDown());
    vertxClose.await(5, TimeUnit.SECONDS);
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + server.actualPort();
  }

  /** 收集回调：思考/正文分别拼接，统计终态次数 */
  private static final class Collector implements LlmClient.Listener {
    final StringBuilder reasoning = new StringBuilder();
    final StringBuilder answer = new StringBuilder();
    final AtomicInteger finished = new AtomicInteger();
    final AtomicReference<Throwable> error = new AtomicReference<>();
    final CountDownLatch terminal = new CountDownLatch(1);

    @Override
    public void onDelta(StreamProto.ContentKind kind, String text) {
      if (kind == StreamProto.ContentKind.CONTENT_KIND_REASONING) {
        reasoning.append(text);
      } else {
        answer.append(text);
      }
    }

    @Override
    public void onFinished() {
      finished.incrementAndGet();
      terminal.countDown();
    }

    @Override
    public void onError(Throwable t) {
      error.set(t);
      terminal.countDown();
    }

    boolean await() throws InterruptedException {
      return terminal.await(15, TimeUnit.SECONDS);
    }
  }

  @Test
  @DisplayName("OpenAI 兼容：Bearer 鉴权 + system/messages 请求体 + 思考/正文分流 + [DONE] 收尾")
  void openAiCompatibleRoundTrip() throws Exception {
    sseBody = String.join("\n\n",
      "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"先想\"}}]}",
      "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}",
      "data: {\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}",
      "data: [DONE]",
      "");
    OpenAiCompatibleClient client = new OpenAiCompatibleClient(
      vertx, baseUrl(), "sk-test", "deepseek-chat", "系统提示");
    Collector c = new Collector();

    client.stream(List.of(), "提问", c);
    assertTrue(c.await(), "应在超时前到达终态");
    client.close();

    assertNull(c.error.get());
    assertEquals("先想", c.reasoning.toString());
    assertEquals("你好世界", c.answer.toString());
    assertEquals(1, c.finished.get(), "终态恰一次");

    assertEquals("Bearer sk-test", receivedHeaders.get("authorization"));
    JsonObject body = receivedBody.get();
    assertEquals("deepseek-chat", body.getString("model"));
    assertTrue(body.getBoolean("stream"));
    var messages = body.getJsonArray("messages");
    assertEquals("system", messages.getJsonObject(0).getString("role"));
    assertEquals("系统提示", messages.getJsonObject(0).getString("content"));
    assertEquals("user", messages.getJsonObject(1).getString("role"));
    assertEquals("提问", messages.getJsonObject(1).getString("content"));
  }

  @Test
  @DisplayName("Anthropic：x-api-key + version 头 + max_tokens/system 必填字段 + message_stop 收尾")
  void anthropicRoundTrip() throws Exception {
    sseBody = String.join("\n\n",
      "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"思考\"}}",
      "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"回答\"}}",
      "event: message_stop\ndata: {\"type\":\"message_stop\"}",
      "");
    AnthropicClient client = new AnthropicClient(
      vertx, baseUrl(), "sk-ant", "claude-sonnet-4-5", "系统提示", 1024, "2023-06-01");
    Collector c = new Collector();

    client.stream(List.of(), "提问", c);
    assertTrue(c.await(), "应在超时前到达终态");
    client.close();

    assertNull(c.error.get());
    assertEquals("思考", c.reasoning.toString());
    assertEquals("回答", c.answer.toString());
    assertEquals(1, c.finished.get());

    assertEquals("sk-ant", receivedHeaders.get("x-api-key"));
    assertEquals("2023-06-01", receivedHeaders.get("anthropic-version"));
    JsonObject body = receivedBody.get();
    assertEquals(1024, body.getInteger("max_tokens"));
    assertEquals("系统提示", body.getString("system"));
    assertEquals("claude-sonnet-4-5", body.getString("model"));
  }

  @Test
  @DisplayName("HTTP 非 200：转成 onError（带响应体），不产生 finished")
  void httpErrorSurfacesAsFailure() throws Exception {
    status = 500;
    sseBody = "{\"error\":\"boom\"}";
    OpenAiCompatibleClient client = new OpenAiCompatibleClient(
      vertx, baseUrl(), "sk-test", "m", "");
    Collector c = new Collector();

    client.stream(List.of(), "提问", c);
    assertTrue(c.await(), "错误也应终态");
    client.close();

    assertNotNull(c.error.get());
    assertTrue(c.error.get().getMessage().contains("500"), c.error.get().getMessage());
    assertEquals(0, c.finished.get());
  }

  @Test
  @DisplayName("连接在 [DONE] 前关闭：onError，不把半截回答当正常完成")
  void prematureCloseSurfacesAsError() throws Exception {
    sseBody = String.join("\n\n",
      "data: {\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}",
      "");
    OpenAiCompatibleClient client = new OpenAiCompatibleClient(
      vertx, baseUrl(), "sk-test", "m", "");
    Collector c = new Collector();

    client.stream(List.of(), "提问", c);
    assertTrue(c.await(), "截断也应终态");
    client.close();

    assertNotNull(c.error.get());
    assertTrue(c.error.get() instanceof StreamAbortedException, "应识别为流中断");
    assertEquals(0, c.finished.get());
  }

  @Test
  @DisplayName("流内 error 事件：onError 且不再 finished")
  void inStreamErrorEvent() throws Exception {
    sseBody = String.join("\n\n",
      "data: {\"error\":{\"message\":\"context length exceeded\"}}",
      "");
    OpenAiCompatibleClient client = new OpenAiCompatibleClient(
      vertx, baseUrl(), "sk-test", "m", "");
    Collector c = new Collector();

    client.stream(List.of(), "提问", c);
    assertTrue(c.await(), "错误也应终态");
    client.close();

    assertTrue(c.error.get().getMessage().contains("context length exceeded"));
    assertEquals(0, c.finished.get());
  }
}
