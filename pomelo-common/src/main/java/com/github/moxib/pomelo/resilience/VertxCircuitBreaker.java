package com.github.moxib.pomelo.resilience;

import com.github.moxib.pomelo.metrics.PomeloMetrics;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.internal.ContextInternal;

import java.util.function.Supplier;

/**
 * Resilience4j {@link CircuitBreaker} 的 Vert.x {@link Future} 适配器。
 * <p>
 * 直接基于 {@code tryAcquirePermission()} 与 {@code onResult/onError} 桥接异步周期，
 * 避免 {@code CompletionStage} 双向转换开销，并保证 EventLoop 非阻塞。
 */
public final class VertxCircuitBreaker {

  private VertxCircuitBreaker() {}

  /**
   * 在熔断器保护下执行异步 {@link Future} 调用；被熔断时直接返回失败的
   * {@link CallNotPermittedException}。
   */
  public static <T> Future<T> executeFuture(CircuitBreaker circuitBreaker, Supplier<Future<T>> supplier) {
    ContextInternal ctx = ContextInternal.current();
    Promise<T> promise = ctx != null ? ctx.promise() : Promise.promise();

    if (!circuitBreaker.tryAcquirePermission()) {
      promise.fail(CallNotPermittedException.createCallNotPermittedException(circuitBreaker));
      return promise.future();
    }

    long start = circuitBreaker.getCurrentTimestamp();
    try {
      supplier.get().onComplete(result -> {
        long duration = circuitBreaker.getCurrentTimestamp() - start;
        if (result.failed()) {
          circuitBreaker.onError(duration, circuitBreaker.getTimestampUnit(), result.cause());
          promise.fail(result.cause());
        } else {
          circuitBreaker.onResult(duration, circuitBreaker.getTimestampUnit(), result.result());
          promise.complete(result.result());
        }
      });
    } catch (Exception exception) {
      long duration = circuitBreaker.getCurrentTimestamp() - start;
      circuitBreaker.onError(duration, circuitBreaker.getTimestampUnit(), exception);
      promise.fail(exception);
    }

    return promise.future();
  }

  /**
   * 返回受熔断器装饰的 {@link Supplier}，便于多次延迟触发。
   */
  public static <T> Supplier<Future<T>> decorateFuture(CircuitBreaker circuitBreaker, Supplier<Future<T>> supplier) {
    return () -> executeFuture(circuitBreaker, supplier);
  }

  /**
   * 将固定名称的熔断器注册表绑定到全局 {@link PomeloMetrics} Prometheus 注册表。
   */
  public static void bindMetrics(CircuitBreakerRegistry registry) {
    TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(PomeloMetrics.registry());
  }
}
