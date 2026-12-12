package com.github.moxib.pomelo.common;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.http.HttpServerRequest;

/**
 * HTTP 客户端真实 IP 解析工具。
 * <p>
 * 仅当直连对端 {@code remoteAddress} 属于受信任内网/回环代理且未关闭 {@code api.http.trustProxy}
 * 时，才解析 {@code X-Forwarded-For}（从右向左剥离可信代理，防止客户端伪造头部绕过限流）与
 * {@code X-Real-IP}；否则直接返回对端地址。所有候选 IP 仅做纯字面量校验，不触发 DNS 解析。
 */
public final class ClientIpUtil {

  private static final String UNKNOWN = "unknown";

  private ClientIpUtil() {}

  /**
   * 从 Vert.x {@link HttpServerRequest} 中解析客户端真实 IP。
   */
  public static String resolve(HttpServerRequest request) {
    if (request == null) {
      return UNKNOWN;
    }
    var addr = request.remoteAddress();
    String remoteIp = addr != null ? addr.hostAddress() : null;
    boolean trustProxy = ConfigHolder.getBoolean("api.http.trustProxy", true);
    return resolve(
      remoteIp,
      request.getHeader("X-Forwarded-For"),
      request.getHeader("X-Real-IP"),
      trustProxy
    );
  }

  /**
   * 解析客户端真实 IP（便于单元测试直接传入请求头与对端地址）。
   */
  public static String resolve(
    String remoteIp, String xForwardedFor, String xRealIp, boolean trustProxy) {
    String remote = normalizeIp(remoteIp);
    String fallback = remote != null ? remote : UNKNOWN;

    if (!trustProxy || remote == null || !isTrustedProxyIp(remote)) {
      return fallback;
    }

    String fromXff = resolveFromForwardedFor(xForwardedFor);
    if (fromXff != null) {
      return fromXff;
    }

    String fromRealIp = normalizeIp(xRealIp);
    return fromRealIp != null ? fromRealIp : fallback;
  }

  private static String resolveFromForwardedFor(String xForwardedFor) {
    if (xForwardedFor == null || xForwardedFor.isBlank()) {
      return null;
    }
    String[] parts = xForwardedFor.split(",");
    String leftmostValid = null;
    // 先从左记录第一个合法 IP 作兜底（应对全内网链路），再从右找第一个非可信代理 IP
    for (String part : parts) {
      String candidate = normalizeIp(part);
      if (candidate != null) {
        leftmostValid = candidate;
        break;
      }
    }
    for (int i = parts.length - 1; i >= 0; i--) {
      String candidate = normalizeIp(parts[i]);
      if (candidate != null && !isTrustedProxyIp(candidate)) {
        return candidate;
      }
    }
    return leftmostValid;
  }

  static String normalizeIp(String raw) {
    if (raw == null) {
      return null;
    }
    String s = raw.trim();
    if (s.isEmpty() || UNKNOWN.equalsIgnoreCase(s)) {
      return null;
    }
    if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
      s = s.substring(1, s.length() - 1).trim();
    }
    if (s.startsWith("[")) {
      int close = s.indexOf(']');
      if (close <= 1) {
        return null;
      }
      s = s.substring(1, close);
    } else {
      int firstColon = s.indexOf(':');
      int lastColon = s.lastIndexOf(':');
      if (firstColon > 0 && firstColon == lastColon && s.indexOf('.') > 0) {
        s = s.substring(0, firstColon);
      }
    }
    int zone = s.indexOf('%');
    if (zone > 0) {
      s = s.substring(0, zone);
    }
    if (parseIpv4(s) != null) {
      return s;
    }
    if (isValidIpv6(s)) {
      return s.toLowerCase();
    }
    return null;
  }

  static boolean isTrustedProxyIp(String ip) {
    int[] v4 = parseIpv4(ip);
    if (v4 != null) {
      return isTrustedIpv4(v4);
    }
    String lower = ip.toLowerCase();
    if ("::1".equals(lower) || "0:0:0:0:0:0:0:1".equals(lower)) {
      return true;
    }
    if (lower.startsWith("::ffff:")) {
      int[] mapped = parseIpv4(lower.substring("::ffff:".length()));
      return mapped != null && isTrustedIpv4(mapped);
    }
    int colon = lower.indexOf(':');
    if (colon > 0 && colon <= 4) {
      try {
        int firstWord = Integer.parseInt(lower.substring(0, colon), 16);
        // ULA fc00::/7 与 link-local fe80::/10
        return (firstWord & 0xfe00) == 0xfc00 || (firstWord & 0xffc0) == 0xfe80;
      } catch (NumberFormatException ignored) {
        return false;
      }
    }
    return false;
  }

  private static boolean isTrustedIpv4(int[] o) {
    if (o[0] == 127 || o[0] == 10) {
      return true;
    }
    if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) {
      return true;
    }
    if (o[0] == 192 && o[1] == 168) {
      return true;
    }
    return o[0] == 169 && o[1] == 254;
  }

  private static int[] parseIpv4(String s) {
    int[] octets = new int[4];
    int part = 0;
    int val = -1;
    int len = s.length();
    for (int i = 0; i < len; i++) {
      char c = s.charAt(i);
      if (c == '.') {
        if (val < 0 || part >= 3) {
          return null;
        }
        octets[part++] = val;
        val = -1;
      } else if (c >= '0' && c <= '9') {
        if (val == 0) {
          return null;
        }
        val = val < 0 ? (c - '0') : (val * 10 + (c - '0'));
        if (val > 255) {
          return null;
        }
      } else {
        return null;
      }
    }
    if (part != 3 || val < 0) {
      return null;
    }
    octets[3] = val;
    return octets;
  }

  private static boolean isValidIpv6(String s) {
    if (s.isEmpty() || !s.contains(":")) {
      return false;
    }
    int doubleColon = s.indexOf("::");
    if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) {
      return false;
    }
    String[] segments = s.split(":", -1);
    if (segments.length > 8) {
      return false;
    }
    int nonEmpty = 0;
    for (int i = 0; i < segments.length; i++) {
      String seg = segments[i];
      if (seg.isEmpty()) {
        continue;
      }
      if (i == segments.length - 1 && seg.contains(".") && parseIpv4(seg) != null) {
        nonEmpty += 2;
        continue;
      }
      if (seg.length() > 4) {
        return false;
      }
      for (int j = 0; j < seg.length(); j++) {
        char c = seg.charAt(j);
        boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        if (!hex) {
          return false;
        }
      }
      nonEmpty++;
    }
    return doubleColon >= 0 ? nonEmpty <= 7 : nonEmpty == 8;
  }
}
