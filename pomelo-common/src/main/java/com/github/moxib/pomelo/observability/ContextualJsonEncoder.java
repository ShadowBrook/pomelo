package com.github.moxib.pomelo.observability;

import ch.qos.logback.classic.encoder.JsonEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.reactiverse.contextual.logging.ContextualData;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/**
 * 扩展 Logback 1.5 内置 {@link JsonEncoder}，在同步编码日志时将
 * {@link ContextualData#getAll()}（Vert.x duplicated context 本地数据）合并进 JSON 的 {@code mdc} 字段。
 * <p>
 * 默认 {@link JsonEncoder} 仅读取基于 ThreadLocal 的 {@link ILoggingEvent#getMDCPropertyMap()}，
 * 本类无需引入额外 JSON 依赖即可在异步链路中自动输出 {@code traceId}/{@code userId}/{@code messageId}。
 */
public class ContextualJsonEncoder extends JsonEncoder {

  private static final Class<?>[] INTERFACES = new Class<?>[]{ILoggingEvent.class};

  @Override
  public byte[] encode(ILoggingEvent event) {
    if (event == null) {
      return super.encode(null);
    }
    Map<String, String> contextual = ContextualData.getAll();
    if (contextual == null || contextual.isEmpty()) {
      return super.encode(event);
    }
    Map<String, String> merged = new HashMap<>();
    Map<String, String> existing = event.getMDCPropertyMap();
    if (existing != null && !existing.isEmpty()) {
      merged.putAll(existing);
    }
    merged.putAll(contextual);
    ILoggingEvent wrapped = (ILoggingEvent) Proxy.newProxyInstance(
      ILoggingEvent.class.getClassLoader(),
      INTERFACES,
      (proxy, method, args) -> {
        String name = method.getName();
        if ("getMDCPropertyMap".equals(name) || "getMdc".equals(name)) {
          return merged;
        }
        return method.invoke(event, args);
      });
    return super.encode(wrapped);
  }
}
