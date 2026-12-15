package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.llm.AbstractSseChatClient;
import com.github.moxib.pomelo.llm.LlmClientFactory;

import java.util.Map;

/**
 * 服务端 AI 代答配置（读 `ai:` 段，与 pomelo-ai 共用同一份配置语义，
 * 环境变量用 POMELO_AI_* 覆盖）。
 * <p>
 * 代答模式：C2C 收件人是 AI 账号（stream.botUserIds 白名单）且该账号**没有在线路由**时，
 * 由 logic-server 自己调模型完成流式回复——bot 进程停着/升级中也照样能聊。
 * bot 在线时一律走 bot 路径，二者以「投递瞬间的路由存在性」互斥。
 */
public record AiConfig(
  boolean serverFallback,
  String format,
  String baseUrl,
  String apiKey,
  String model,
  String systemPrompt,
  int maxTokens,
  String anthropicVersion,
  int historyTurns,
  int batchIntervalMs,
  int dailyQuota,
  long inflightTtlMs
) {

  private static final long DEFAULT_INFLIGHT_TTL_MS = 240_000L;

  public static AiConfig fromConfig() {
    return fromConfig(Map.of());
  }

  /** 基于数据库动态配置覆盖默认 ConfigHolder 构建 AiConfig */
  public static AiConfig fromConfig(Map<String, String> overrides) {
    return new AiConfig(
      bool(overrides, "ai.serverFallback", true),
      str(overrides, "ai.format", "echo"),
      str(overrides, "ai.baseUrl", ""),
      str(overrides, "ai.apiKey", ""),
      str(overrides, "ai.model", ""),
      str(overrides, "ai.systemPrompt", "你是 Pomelo IM 里的 AI 助手，用简体中文简洁回答，输出使用 Markdown。"),
      integer(overrides, "ai.maxTokens", 8192),
      str(overrides, "ai.anthropicVersion", "2023-06-01"),
      ConfigHolder.getInt("ai.historyTurns", 6),
      ConfigHolder.getInt("ai.batchIntervalMs", 150),
      // 每用户每日代答次数上限（0=不限）：服务端 key 计费，必须兜底防滥用
      ConfigHolder.getInt("ai.dailyQuota", 100),
      // 单用户单流占用时长：超时自动释放，避免异常退出后该用户永久"生成中"。
      // 必须长于模型整条流的最长存活时间：锁先于流过期，用户紧接着的提问会与上一条并行生成
      Math.max(ConfigHolder.getLong("ai.inflightTtlMs", DEFAULT_INFLIGHT_TTL_MS),
        AbstractSseChatClient.STREAM_TIMEOUT_MS + 60_000L));
  }

  private static String str(Map<String, String> overrides, String key, String def) {
    if (overrides != null && overrides.containsKey(key)) {
      String v = overrides.get(key);
      return v != null ? v : def;
    }
    return ConfigHolder.getString(key, def);
  }

  private static int integer(Map<String, String> overrides, String key, int def) {
    if (overrides != null && overrides.containsKey(key)) {
      try {
        return Integer.parseInt(overrides.get(key).trim());
      } catch (Exception ignored) {
        return def;
      }
    }
    return ConfigHolder.getInt(key, def);
  }

  private static boolean bool(Map<String, String> overrides, String key, boolean def) {
    if (overrides != null && overrides.containsKey(key)) {
      String v = overrides.get(key);
      if (v != null && !v.isBlank()) {
        return Boolean.parseBoolean(v.trim());
      }
    }
    return ConfigHolder.getBoolean(key, def);
  }

  /** 代答可用：显式开启，且非 echo 时必须配了 key（echo 无需凭据，用于本地验收） */
  public boolean usable() {
    if (!serverFallback) {
      return false;
    }
    return "echo".equals(format) || !apiKey.isEmpty();
  }

  public LlmClientFactory.Settings toLlmSettings() {
    return new LlmClientFactory.Settings(format, baseUrl, apiKey, model,
      systemPrompt, maxTokens, anthropicVersion);
  }
}
