package com.github.moxib.pomelo.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiVerticleRateLimitTest {

  @Test
  void allowsUpToLimitPerIpAndIsolatesOtherIps() {
    ApiVerticle verticle = new ApiVerticle(null);
    for (int i = 0; i < 30; i++) {
      assertTrue(verticle.allowAuthRequest("192.0.2.10"), "request " + i + " should be allowed");
    }
    assertFalse(verticle.allowAuthRequest("192.0.2.10"), "31st request for same IP should be rejected");
    assertTrue(verticle.allowAuthRequest("192.0.2.11"), "different IP should have its own quota");
  }
}
