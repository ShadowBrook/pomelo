package com.github.moxib.pomelo.gateway.handler;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionLimiterTest {

  @Test
  void enforcesPerIpAndTotalLimits() {
    ConnectionLimiter limiter = new ConnectionLimiter(3, 2);

    assertTrue(limiter.tryAcquire("10.0.0.1"));
    assertTrue(limiter.tryAcquire("10.0.0.1"));
    assertFalse(limiter.tryAcquire("10.0.0.1"));
    assertEquals(2, limiter.activeConnectionsForIp("10.0.0.1"));
    assertEquals(2, limiter.activeConnections());

    assertTrue(limiter.tryAcquire("10.0.0.2"));
    assertFalse(limiter.tryAcquire("10.0.0.3"));
    assertEquals(3, limiter.activeConnections());

    limiter.release("10.0.0.1");
    assertEquals(1, limiter.activeConnectionsForIp("10.0.0.1"));
    assertTrue(limiter.tryAcquire("10.0.0.3"));
  }

  @Test
  void nonPositiveLimitsDisableEnforcement() {
    ConnectionLimiter limiter = new ConnectionLimiter(0, 0);
    for (int i = 0; i < 10; i++) {
      assertTrue(limiter.tryAcquire("10.0.0.1"));
    }
    assertEquals(10, limiter.activeConnections());
  }
}
