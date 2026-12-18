package com.github.moxib.pomelo.gateway.handler;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import io.vertx.core.net.SocketAddress;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 网关接入连接数限流器（全局上限 + 单 IP 并发上限）。
 * <p>
 * 防止恶意慢连接或突发建连耗尽单机文件描述符（FD）与内存。
 * 阈值配置为 {@code <= 0} 时表示不限制。
 */
public final class ConnectionLimiter {

  private final int maxConnections;
  private final int maxConnectionsPerIp;
  private final AtomicInteger total = new AtomicInteger();
  private final ConcurrentHashMap<String, AtomicInteger> perIp = new ConcurrentHashMap<>();

  public static ConnectionLimiter fromConfig() {
    int maxTotal = ConfigHolder.getInt("gateway.maxConnections", 100_000);
    int maxPerIp = ConfigHolder.getInt("gateway.maxConnectionsPerIp", 500);
    return new ConnectionLimiter(maxTotal, maxPerIp);
  }

  public ConnectionLimiter(int maxConnections, int maxConnectionsPerIp) {
    this.maxConnections = maxConnections;
    this.maxConnectionsPerIp = maxConnectionsPerIp;
  }

  public boolean tryAcquire(SocketAddress remoteAddress) {
    String ip = extractIp(remoteAddress);
    return tryAcquire(ip);
  }

  public boolean tryAcquire(String ip) {
    if (maxConnections > 0) {
      int current = total.incrementAndGet();
      if (current > maxConnections) {
        total.decrementAndGet();
        PomeloMetrics.counter("im.gateway.connection.rejected", "reason", "max_total").increment();
        return false;
      }
    } else {
      total.incrementAndGet();
    }

    if (maxConnectionsPerIp > 0 && ip != null && !ip.isEmpty()) {
      AtomicInteger counter = perIp.computeIfAbsent(ip, k -> new AtomicInteger());
      if (counter.incrementAndGet() > maxConnectionsPerIp) {
        counter.decrementAndGet();
        total.decrementAndGet();
        cleanupIpIfZero(ip, counter);
        PomeloMetrics.counter("im.gateway.connection.rejected", "reason", "max_per_ip").increment();
        return false;
      }
    }
    return true;
  }

  public void release(SocketAddress remoteAddress) {
    release(extractIp(remoteAddress));
  }

  public void release(String ip) {
    total.updateAndGet(v -> Math.max(0, v - 1));
    if (maxConnectionsPerIp > 0 && ip != null && !ip.isEmpty()) {
      AtomicInteger counter = perIp.get(ip);
      if (counter != null && counter.decrementAndGet() <= 0) {
        cleanupIpIfZero(ip, counter);
      }
    }
  }

  public int activeConnections() {
    return total.get();
  }

  public int activeConnectionsForIp(String ip) {
    AtomicInteger counter = perIp.get(ip);
    return counter != null ? Math.max(0, counter.get()) : 0;
  }

  private void cleanupIpIfZero(String ip, AtomicInteger counter) {
    if (counter.get() <= 0) {
      perIp.remove(ip, counter);
    }
  }

  private static String extractIp(SocketAddress remoteAddress) {
    if (remoteAddress == null) {
      return "";
    }
    String host = remoteAddress.hostAddress();
    return host != null ? host : "";
  }
}
