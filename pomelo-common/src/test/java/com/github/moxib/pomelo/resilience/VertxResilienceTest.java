package com.github.moxib.pomelo.resilience;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(VertxExtension.class)
class VertxResilienceTest {

  @Test
  void circuitBreakerOpensAfterFailuresAndRejectsWithoutInvokingSupplier(Vertx vertx, VertxTestContext ctx) {
    CircuitBreakerConfig config = CircuitBreakerConfig.custom()
      .slidingWindowSize(2)
      .minimumNumberOfCalls(2)
      .failureRateThreshold(50)
      .waitDurationInOpenState(Duration.ofSeconds(30))
      .build();
    CircuitBreaker cb = CircuitBreaker.of("test-cb", config);
    AtomicInteger invocations = new AtomicInteger();

    var decorated = VertxCircuitBreaker.<String>decorateFuture(cb, () -> {
      invocations.incrementAndGet();
      return Future.failedFuture(new IllegalStateException("downstream down"));
    });

    vertx.runOnContext(v -> decorated.get()
      .recover(err -> decorated.get())
      .onComplete(second -> {
        assertTrue(second.failed());
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        VertxCircuitBreaker.executeFuture(cb, () -> {
          invocations.incrementAndGet();
          return Future.succeededFuture("should-not-run");
        }).onComplete(third -> {
          assertTrue(third.failed());
          assertInstanceOf(CallNotPermittedException.class, third.cause());
          assertEquals(2, invocations.get());
          ctx.completeNow();
        });
      }));
  }

  @Test
  void circuitBreakerRecordsSuccessAndSyncException(Vertx vertx, VertxTestContext ctx) {
    CircuitBreaker cb = CircuitBreaker.ofDefaults("test-cb-sync");
    vertx.runOnContext(v -> VertxCircuitBreaker.executeFuture(cb, () -> Future.succeededFuture("ok"))
      .compose(res -> {
        assertEquals("ok", res);
        return VertxCircuitBreaker.<String>executeFuture(cb, () -> {
          throw new IllegalArgumentException("sync boom");
        }).recover(err -> {
          assertInstanceOf(IllegalArgumentException.class, err);
          return Future.succeededFuture("recovered");
        });
      })
      .onComplete(ctx.succeeding(res -> {
        assertEquals("recovered", res);
        ctx.completeNow();
      })));
  }

  @Test
  void rateLimiterFailsFastWithoutBlockingEventLoop(Vertx vertx, VertxTestContext ctx) {
    RateLimiter limiter = VertxRateLimiter.createNonBlocking("test-rl", 2, Duration.ofSeconds(60));
    AtomicInteger invocations = new AtomicInteger();

    vertx.runOnContext(v -> VertxRateLimiter.executeFuture(limiter, () -> {
        invocations.incrementAndGet();
        return Future.succeededFuture("1");
      })
      .compose(r1 -> VertxRateLimiter.executeFuture(limiter, () -> {
        invocations.incrementAndGet();
        return Future.succeededFuture("2");
      }))
      .compose(r2 -> VertxRateLimiter.executeFuture(limiter, () -> {
        invocations.incrementAndGet();
        return Future.succeededFuture("3");
      }))
      .onComplete(res -> {
        assertTrue(res.failed());
        assertInstanceOf(RequestNotPermitted.class, res.cause());
        assertEquals(2, invocations.get());
        ctx.completeNow();
      }));
  }

  @Test
  void rateLimiterSchedulesDelayedExecutionOnVertxTimer(Vertx vertx, VertxTestContext ctx) {
    RateLimiterConfig config = RateLimiterConfig.custom()
      .limitForPeriod(1)
      .limitRefreshPeriod(Duration.ofMillis(80))
      .timeoutDuration(Duration.ofMillis(500))
      .build();
    RateLimiter limiter = RateLimiter.of("test-rl-delayed", config);

    vertx.runOnContext(v -> VertxRateLimiter.executeFuture(limiter, () -> Future.succeededFuture("first"), vertx)
      .compose(first -> {
        assertEquals("first", first);
        return VertxRateLimiter.executeFuture(limiter, () -> Future.succeededFuture("second"), vertx);
      })
      .onComplete(ctx.succeeding(second -> {
        assertEquals("second", second);
        ctx.completeNow();
      })));
  }
}
