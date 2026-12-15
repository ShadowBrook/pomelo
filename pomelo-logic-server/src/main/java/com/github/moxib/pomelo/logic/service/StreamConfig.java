package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.config.ConfigHolder;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 流式回复通道配置（conf/config.yaml stream 段）。
 * botUserIds 为空即整条通道关闭：C2C 不预下发 stream_id，上行分片一律拒绝。
 */
public record StreamConfig(Set<Long> botUserIds, int maxChunkBytes, long maxStreamBytes, long expectTtlMs) {

  private static final String CONFIG_PREFIX = "stream.";

  public static StreamConfig fromConfig() {
    return fromConfig(Map.of());
  }

  /** 基于数据库动态配置覆盖默认 ConfigHolder 构建 StreamConfig */
  public static StreamConfig fromConfig(Map<String, String> overrides) {
    String botUserIds = str(overrides, CONFIG_PREFIX + "botUserIds", "");
    return new StreamConfig(
      parseBotIds(botUserIds),
      ConfigHolder.getInt(CONFIG_PREFIX + "maxChunkBytes", 64 * 1024),
      ConfigHolder.getLong(CONFIG_PREFIX + "maxStreamBytes", 256L * 1024),
      ConfigHolder.getLong(CONFIG_PREFIX + "expectTtlMs", 600_000L));
  }

  private static String str(Map<String, String> overrides, String key, String def) {
    if (overrides != null && overrides.containsKey(key)) {
      String v = overrides.get(key);
      return v != null ? v : def;
    }
    return ConfigHolder.getString(key, def);
  }

  public boolean enabled() {
    return !botUserIds.isEmpty();
  }

  public boolean isBot(long userId) {
    return botUserIds.contains(userId);
  }

  /** 逗号分隔的 im_user.id 白名单；空白段与非法值跳过 */
  private static Set<Long> parseBotIds(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    return Arrays.stream(raw.split(","))
      .map(String::trim)
      .filter(s -> !s.isEmpty())
      .map(s -> {
        try {
          return Long.parseLong(s);
        } catch (NumberFormatException e) {
          return null;
        }
      })
      .filter(Objects::nonNull)
      .collect(Collectors.toUnmodifiableSet());
  }
}
