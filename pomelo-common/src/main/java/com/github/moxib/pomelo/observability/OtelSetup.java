package com.github.moxib.pomelo.observability;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.vertx.core.spi.VertxTracerFactory;
import io.vertx.tracing.opentelemetry.OpenTelemetryTracingFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OpenTelemetry 追踪工厂装配入口。
 * 当 {@code tracing.enabled=true} 时挂载 Vert.x 5 的 {@link OpenTelemetryTracingFactory}，
 * 复用 {@link GlobalOpenTelemetry}（支持 {@code -javaagent} 或外部 SDK 初始化及 OTLP 上报）。
 */
public final class OtelSetup {

  private static final Logger LOG = LoggerFactory.getLogger(OtelSetup.class);

  private OtelSetup() {}

  public static VertxTracerFactory createIfEnabled() {
    if (!ConfigHolder.getBoolean("tracing.enabled", false)) {
      return null;
    }
    LOG.info("OpenTelemetry 链路追踪已启用（使用 GlobalOpenTelemetry）");
    return new OpenTelemetryTracingFactory(GlobalOpenTelemetry.get());
  }
}
