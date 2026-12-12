package com.github.moxib.pomelo.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ClientIpUtilTest {

  @Test
  void ignoresForwardedHeadersWhenDirectPublicClient() {
    String ip = ClientIpUtil.resolve(
      "203.0.113.9",
      "198.51.100.1, 198.51.100.2",
      "198.51.100.3",
      true
    );
    assertEquals("203.0.113.9", ip);
  }

  @Test
  void ignoresForwardedHeadersWhenTrustProxyDisabled() {
    String ip = ClientIpUtil.resolve(
      "127.0.0.1",
      "203.0.113.5",
      "203.0.113.6",
      false
    );
    assertEquals("127.0.0.1", ip);
  }

  @Test
  void takesRightmostNonProxyIpFromForwardedForToBlockSpoofing() {
    String ip = ClientIpUtil.resolve(
      "172.18.0.5",
      "198.51.100.99, 203.0.113.42, 10.0.0.2",
      null,
      true
    );
    assertEquals("203.0.113.42", ip);
  }

  @Test
  void fallsBackToLeftmostValidPrivateIpWhenEntireChainIsPrivate() {
    String ip = ClientIpUtil.resolve(
      "127.0.0.1",
      "unknown, 192.168.1.25, 10.0.0.2",
      null,
      true
    );
    assertEquals("192.168.1.25", ip);
  }

  @Test
  void fallsBackToXRealIpAndStripsPortOrIpv6Brackets() {
    assertEquals(
      "203.0.113.7",
      ClientIpUtil.resolve("127.0.0.1", "not-an-ip", "203.0.113.7:54321", true)
    );
    assertEquals(
      "2001:db8::1",
      ClientIpUtil.resolve("::1", "[2001:DB8::1]:8443", null, true)
    );
  }
}
