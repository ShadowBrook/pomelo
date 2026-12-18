package com.github.moxib.pomelo.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapSetter;
import io.reactiverse.contextual.logging.ContextualData;
import io.vertx.core.MultiMap;
import io.vertx.core.internal.ContextInternal;

import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 链路追踪与 Vert.x 请求级日志上下文透传工具。
 * <p>
 * 基于 {@link ContextualData}（reactiverse-contextual-logging，底层为 Vert.x duplicated context local data），
 * 避免使用基于 ThreadLocal 的 SLF4J MDC 在 EventLoop 异步切换时丢失或串请求污染；
 * 跨 EventBus 调用仍需通过消息头显式传递并由消费端重新 {@link #bind(String, String, String)}。
 */
public final class TraceContext {

  public static final String HEADER_TRACEPARENT = "traceparent";
  public static final String HEADER_TRACE_ID = "x-trace-id";
  public static final String HEADER_USER_ID = "x-user-id";
  public static final String HEADER_MESSAGE_ID = "x-message-id";

  public static final String KEY_TRACE_ID = "traceId";
  public static final String KEY_USER_ID = "userId";
  public static final String KEY_MESSAGE_ID = "messageId";

  private static final HexFormat HEX = HexFormat.of();

  private static final TextMapSetter<MultiMap> SETTER = (carrier, key, value) -> {
    if (carrier != null && key != null && value != null) {
      carrier.set(key, value);
    }
  };

  private static final TextMapGetter<MultiMap> GETTER = new TextMapGetter<>() {
    @Override
    public Iterable<String> keys(MultiMap carrier) {
      return carrier == null ? List.of() : carrier.names();
    }

    @Override
    public String get(MultiMap carrier, String key) {
      return carrier == null || key == null ? null : carrier.get(key);
    }
  };

  private TraceContext() {}

  /** 生成 32 位小写十六进制 traceId（W3C Trace Context 格式） */
  public static String newTraceId() {
    byte[] bytes = new byte[16];
    ThreadLocalRandom.current().nextBytes(bytes);
    return HEX.formatHex(bytes);
  }

  /** 生成 16 位小写十六进制 spanId */
  public static String newSpanId() {
    byte[] bytes = new byte[8];
    ThreadLocalRandom.current().nextBytes(bytes);
    return HEX.formatHex(bytes);
  }

  /** 构造 W3C traceparent 头 */
  public static String formatTraceparent(String traceId, String spanId) {
    return "00-" + traceId + "-" + spanId + "-01";
  }

  /** 从当前活跃 OpenTelemetry Span 提取 traceId，无效时返回 null */
  public static String currentOtelTraceId() {
    SpanContext sc = Span.current().getSpanContext();
    return sc != null && sc.isValid() ? sc.getTraceId() : null;
  }

  /** 从请求头或 EventBus 头解析 traceId（优先 W3C traceparent，其次 x-trace-id / x-request-id） */
  public static String extractTraceId(MultiMap headers) {
    if (headers == null) {
      return null;
    }
    String traceparent = headers.get(HEADER_TRACEPARENT);
    if (traceparent != null && !traceparent.isBlank()) {
      String[] parts = traceparent.trim().split("-");
      if (parts.length >= 2 && parts[1].length() == 32) {
        return parts[1];
      }
    }
    String direct = headers.get(HEADER_TRACE_ID);
    if (direct != null && !direct.isBlank()) {
      return direct.trim();
    }
    String reqId = headers.get("x-request-id");
    if (reqId != null && !reqId.isBlank()) {
      return reqId.trim();
    }
    return null;
  }

  /** 从请求头提取 OpenTelemetry Context */
  public static Context extractOtelContext(MultiMap headers) {
    if (headers == null) {
      return Context.current();
    }
    return GlobalOpenTelemetry.getPropagators()
      .getTextMapPropagator()
      .extract(Context.current(), headers, GETTER);
  }

  /** 将链路与业务关联字段写入 EventBus / HTTP 头 */
  public static void inject(MultiMap headers, String traceId, String userId, String messageId) {
    if (headers == null) {
      return;
    }
    GlobalOpenTelemetry.getPropagators()
      .getTextMapPropagator()
      .inject(Context.current(), headers, SETTER);
    String effectiveTraceId = (traceId != null && !traceId.isBlank()) ? traceId : currentOtelTraceId();
    if (effectiveTraceId != null && !effectiveTraceId.isBlank()) {
      headers.set(HEADER_TRACE_ID, effectiveTraceId);
      if (!headers.contains(HEADER_TRACEPARENT) && effectiveTraceId.length() == 32) {
        headers.set(HEADER_TRACEPARENT, formatTraceparent(effectiveTraceId, newSpanId()));
      }
    }
    if (userId != null && !userId.isBlank()) {
      headers.set(HEADER_USER_ID, userId);
    }
    if (messageId != null && !messageId.isBlank()) {
      headers.set(HEADER_MESSAGE_ID, messageId);
    }
  }

  /**
   * 绑定当前 Vert.x duplicated context 的日志上下文字段；
   * 后续同上下文内的异步回调（compose/onSuccess/setTimer/executeBlocking）会自动继承。
   */
  public static void bind(String traceId, String userId, String messageId) {
    putIfPresent(KEY_TRACE_ID, traceId);
    putIfPresent(KEY_USER_ID, userId);
    putIfPresent(KEY_MESSAGE_ID, messageId);
  }

  /**
   * 在独立的 duplicated context 中绑定日志上下文并执行任务。
   * 适用于 TCP/WS 长连接等「多条并发请求共享同一个 Vert.x Context」的场景，避免互相覆盖。
   */
  public static void runInIsolatedContext(
      String traceId,
      String userId,
      String messageId,
      Runnable action) {
    ContextInternal current = ContextInternal.current();
    if (current != null) {
      ContextInternal duplicated = current.duplicate();
      duplicated.dispatch(v -> {
        bind(traceId, userId, messageId);
        action.run();
      });
      return;
    }
    bind(traceId, userId, messageId);
    action.run();
  }

  private static void putIfPresent(String key, String value) {
    if (value != null && !value.isBlank()) {
      ContextualData.put(key, value);
    }
  }
}
