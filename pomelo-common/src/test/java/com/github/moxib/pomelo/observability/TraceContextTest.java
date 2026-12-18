package com.github.moxib.pomelo.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import io.reactiverse.contextual.logging.ContextualData;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Vert.x 请求级日志上下文与 JSON 编码")
class TraceContextTest {

  @Test
  @DisplayName("inject 与 extractTraceId 正确透传 W3C traceparent 与业务字段")
  void propagatesHeaders() {
    String tid = TraceContext.newTraceId();
    assertEquals(32, tid.length());
    MultiMap headers = MultiMap.caseInsensitiveMultiMap();
    TraceContext.inject(headers, tid, "1001", "msg-42");

    assertEquals(tid, TraceContext.extractTraceId(headers));
    assertEquals("1001", headers.get(TraceContext.HEADER_USER_ID));
    assertEquals("msg-42", headers.get(TraceContext.HEADER_MESSAGE_ID));
    assertTrue(headers.get(TraceContext.HEADER_TRACEPARENT).startsWith("00-" + tid + "-"));
  }

  @Test
  @DisplayName("runInIsolatedContext 在异步回调中保留上下文且与并发请求互不污染")
  void isolatesAndPropagatesAcrossAsync() throws Exception {
    Vertx vertx = Vertx.vertx();
    try {
      CompletableFuture<String> resA = new CompletableFuture<>();
      CompletableFuture<String> resB = new CompletableFuture<>();
      CompletableFuture<String> jsonLine = new CompletableFuture<>();

      vertx.runOnContext(v -> {
        TraceContext.runInIsolatedContext("trace-aaa", "u1", "m1", () -> {
          vertx.setTimer(30, id -> {
            resA.complete(ContextualData.get(TraceContext.KEY_TRACE_ID) + ":" + ContextualData.get(TraceContext.KEY_USER_ID));
            ContextualJsonEncoder encoder = new ContextualJsonEncoder();
            LoggerContext lc = new LoggerContext();
            lc.setMDCAdapter(new LogbackMDCAdapter());
            lc.start();
            encoder.setContext(lc);
            encoder.setWithFormattedMessage(true);
            encoder.setWithMessage(false);
            encoder.start();
            LoggingEvent ev = new LoggingEvent("fqcn", lc.getLogger("test.logger"), Level.INFO, "hello json", null, null);
            jsonLine.complete(new String(encoder.encode(ev), StandardCharsets.UTF_8));
          });
        });
        TraceContext.runInIsolatedContext("trace-bbb", "u2", "m2", () ->
          vertx.setTimer(10, id ->
            resB.complete(ContextualData.get(TraceContext.KEY_TRACE_ID) + ":" + ContextualData.get(TraceContext.KEY_USER_ID))));
      });

      assertEquals("trace-aaa:u1", resA.get(5, TimeUnit.SECONDS));
      assertEquals("trace-bbb:u2", resB.get(5, TimeUnit.SECONDS));
      assertNotEquals(resA.get(), resB.get());

      JsonObject parsed = new JsonObject(jsonLine.get(5, TimeUnit.SECONDS));
      assertEquals("hello json", parsed.getString("formattedMessage"));
      JsonObject mdc = parsed.getJsonObject("mdc");
      assertNotNull(mdc);
      assertEquals("trace-aaa", mdc.getString("traceId"));
      assertEquals("u1", mdc.getString("userId"));
      assertEquals("m1", mdc.getString("messageId"));
    } finally {
      vertx.close();
    }
  }
}
