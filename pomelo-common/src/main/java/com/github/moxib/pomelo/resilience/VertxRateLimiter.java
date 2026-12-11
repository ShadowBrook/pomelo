package com.github.moxib.pomelo.resilience;

import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Resilience4j {@link RateLimiter} 的 Vert.x 非阻塞适配器。
 * <p>
 * 基于 {@link RateLimiter#reservePermission(int)} 预留配额：配额立即可用时直接执行；
 * 需要等待且未超出 {@code timeoutDuration} 时通过 {@link Vertx#setTimer} 异步延迟触发，
 * 避免阻塞 Vert.x EventLoop；超出等待窗口则以 {@link RequestNotPermitted} 快速失败。
 */
public final class VertxRateLimiter {

  private VertxRateLimiter() {}

  /**
   * 构造快速失败限流配置（{@code timeoutDuration} 固定为 {@link Duration#ZERO}）。
   */
  public static RateLimiterConfig nonBlockingConfig(int limitForPeriod, Duration limitRefreshPeriod) {
    return RateLimiterConfig.custom()
      .limitForPeriod(limitForPeriod)
      .limitRefreshPeriod(limitRefreshPeriod)
      .timeoutDuration(Duration.ZERO)
      .build();
  }

  /**
   * 创建快速失败 {@link RateLimiter} 实例。
   */
  public static RateLimiter createNonBlocking(String name, int limitForPeriod, Duration limitRefreshPeriod) {
    return RateLimiter.of(name, nonBlockingConfig(limitForPeriod, limitRefreshPeriod));
  }

  /**
   * 在限流器保护下执行异步 {@link Future} 调用（适用于 {@code timeoutDuration = Duration.ZERO} 的快速失败场景）。
   */
  public static <T> Future<T> executeFuture(RateLimiter rateLimiter, Supplier<Future<T>> supplier) {
    return executeFuture(rateLimiter, 1, supplier, null);
  }

  /**
   * 在限流器保护下执行异步 {@link Future} 调用；若配置了等待窗口则通过 {@code vertx.setTimer} 异步延迟。
   */
  public static <T> Future<T> executeFuture(RateLimiter rateLimiter, Supplier<Future<T>> supplier, Vertx vertx) {
    return executeFuture(rateLimiter, 1, supplier, vertx);
  }

  /**
   * 在限流器保护下按指定配额执行异步 {@link Future} 调用。
   */
  public static <T> Future<T> executeFuture(
    RateLimiter rateLimiter, int permits, Supplier<Future<T>> supplier, Vertx vertx) {
    ContextInternal ctx = ContextInternal.current();
    Promise<T> promise = ctx != null ? ctx.promise() : Promise.promise();

    // reservePermission 返回纳秒级等待时长（<0 表示超出 timeoutDuration 拒绝）
    long delay = rateLimiter.reservePermission(permits);
    if (delay < 0) {
      promise.fail(RequestNotPermitted.createRequestNotPermitted(rateLimiter));
    } else if (delay == 0) {
      invokePermitted(promise, rateLimiter, supplier);
    } else if (vertx == null) {
      promise.fail(RequestNotPermitted.createRequestNotPermitted(rateLimiter));
    } else {
      // vertx.setTimer 要求延迟 >= 1ms，不足 1ms 时向上取整为 1ms
      long delayMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(delay));
      vertx.setTimer(delayMs, ignored -> invokePermitted(promise, rateLimiter, supplier));
    }

    return promise.future();
  }

  /**
   * 返回受限流器装饰的 {@link Supplier}（快速失败模式）。
   */
  public static <T> Supplier<Future<T>> decorateFuture(RateLimiter rateLimiter, Supplier<Future<T>> supplier) {
    return decorateFuture(rateLimiter, 1, supplier, null);
  }

  /**
   * 返回受限流器装饰的 {@link Supplier}。
   */
  public static <T> Supplier<Future<T>> decorateFuture(
    RateLimiter rateLimiter, Supplier<Future<T>> supplier, Vertx vertx) {
    return decorateFuture(rateLimiter, 1, supplier, vertx);
  }

  /**
   * 返回受限流器装饰的 {@link Supplier}（指定每次消耗的许可数）。
   */
  public static <T> Supplier<Future<T>> decorateFuture(
    RateLimiter rateLimiter, int permits, Supplier<Future<T>> supplier, Vertx vertx) {
    return () -> executeFuture(rateLimiter, permits, supplier, vertx);
  }

  private static <T> void invokePermitted(Promise<T> promise, RateLimiter rateLimiter, Supplier<Future<T>> supplier) {
    try {
      supplier.get().onComplete(result -> {
        if (result.failed()) {
          rateLimiter.onError(result.cause());
          promise.fail(result.cause());
        } else {
          rateLimiter.onResult(result.result());
          promise.complete(result.result());
        }
      });
    } catch (Exception e) {
      rateLimiter.onError(e);
      promise.fail(e);
    }
  }
}
