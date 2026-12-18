package com.github.moxib.pomelo.runtime;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进程级优雅停机协调器（SIGTERM Shutdown Hook + 摘流标记）。
 * <p>
 * 停机顺序：
 * <ol>
 *   <li>将 {@link #isDraining()} 置为 true，Readiness 探针立即返回 503 通知负载均衡器摘流；</li>
 *   <li>等待 {@code drainDelayMs}（默认 3000ms），给 K8s/LB 留出摘流传播窗口；</li>
 *   <li>调用 {@link Vertx#close()} 触发各 Verticle 的 {@code stop()}，最多阻塞 {@code closeTimeoutMs}。</li>
 * </ol>
 */
public final class GracefulShutdown {

  private static final Logger LOG = LoggerFactory.getLogger(GracefulShutdown.class);

  private static final AtomicBoolean DRAINING = new AtomicBoolean(false);
  private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

  private GracefulShutdown() {}

  public static boolean isDraining() {
    return DRAINING.get();
  }

  /** 仅供单测重置状态 */
  public static void resetForTest() {
    DRAINING.set(false);
  }

  /** 注册 JVM SIGTERM 钩子（同进程仅注册一次） */
  public static void register(Vertx vertx, String serviceName) {
    if (!REGISTERED.compareAndSet(false, true)) {
      return;
    }
    long drainDelayMs = ConfigHolder.getLong("shutdown.drainDelayMs", 3_000L);
    long closeTimeoutMs = ConfigHolder.getLong("shutdown.closeTimeoutMs", 15_000L);
    Thread hook = new Thread(() -> {
      if (!DRAINING.compareAndSet(false, true)) {
        return;
      }
      LOG.info("{} 收到停机信号，进入摘流阶段（drainDelayMs={}）", serviceName, drainDelayMs);
      if (drainDelayMs > 0) {
        try {
          Thread.sleep(drainDelayMs);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      LOG.info("{} 开始关闭 Vert.x 实例（closeTimeoutMs={}）", serviceName, closeTimeoutMs);
      try {
        vertx.close()
          .toCompletionStage()
          .toCompletableFuture()
          .get(Math.max(1_000L, closeTimeoutMs), TimeUnit.MILLISECONDS);
        LOG.info("{} 优雅停机完成", serviceName);
      } catch (Exception e) {
        LOG.warn("{} 停机等待异常: {}", serviceName, e.getMessage());
      }
    }, serviceName.toLowerCase() + "-shutdown-hook");
    Runtime.getRuntime().addShutdownHook(hook);
  }
}
