package com.github.moxib.pomelo.resilience;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.internal.ContextInternal;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * Resilience4j {@link RateLimiter} 的 Vert.x 非阻塞适配器。
 * <p>
 * 强制使用 {@code timeoutDuration = Duration.ZERO} 快速失败语义，防止令牌耗尽时阻塞 Vert.x EventLoop。
 */
public final class VertxRateLimiter {

  private VertxRateLimiter() {}

  /**
   * 构造非阻塞限流配置（{@code timeoutDuration} 固定为 {@link Duration#ZERO}）。
   */
  public static RateLimiterConfig nonBlockingConfig(int limitForPeriod, Duration limitRefreshPeriod) {
    return RateLimiterConfig.custom()
      .limitForPeriod(limitForPeriod)
      .limitRefreshPeriod(limitRefreshPeriod)
      .timeoutDuration(Duration.ZERO)
      .build();
  }

  /**
   * 创建非阻塞 {@link RateLimiter} 实例。
   */
  public static RateLimiter createNonBlocking(String name, int limitForPeriod, Duration limitRefreshPeriod) {
    return RateLimiter.of(name, nonBlockingConfig(limitForPeriod, limitRefreshPeriod));
  }

  /**
   * 在限流器保护下执行异步 {@link Future} 调用；超限时直接返回失败的
   * {@link RequestNotPermitted}。
   */
  public static <T> Future<T> executeFuture(RateLimiter rateLimiter, Supplier<Future<T>> supplier) {
    ContextInternal ctx = ContextInternal.current();
    Promise<T> promise = ctx != null ? ctx.promise() : Promise.promise();

    // 调用方应确保 timeoutDuration 为 Duration.ZERO，避免在 EventLoop 上阻塞等待
    if (!rateLimiter.acquirePermission()) {
      promise.fail(RequestNotPermitted.createRequestNotPermitted(rateLimiter));
      return promise.future();
    }

    try {
      supplier.get().onComplete(result -> {
        if (result.failed()) {
          promise.fail(result.cause());
        } else {
          promise.complete(result.result());
        }
      });
    } catch (Exception exception) {
      promise.fail(exception);
    }

    return promise.future();
  }

  /**
   * 返回受限流器装饰的 {@link Supplier}。
   */
  public static <T> Supplier<Future<T>> decorateFuture(RateLimiter rateLimiter, Supplier<Future<T>> supplier) {
    return () -> executeFuture(rateLimiter, supplier);
  }
}
