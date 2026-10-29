package com.github.moxib.pomelo.ai;

import com.github.moxib.pomelo.config.ConfigHolder;

/**
 * bot 进程配置：统一走 {@link ConfigHolder} + conf/config.yaml 的 `ai:` 段，
 * 环境变量可用 POMELO_ 前缀覆盖（驼峰路径按下划线形态表达，如
 * {@code POMELO_AI_BOT_USER_NAME → ai.botUserName}、{@code POMELO_AI_DEEPSEEK_API_KEY → ai.deepseekApiKey}）。
 * provider=echo 为内置假流式（PR1 端到端验收用），deepseek 为真实模型（PR2）。
 */
public record AiBotConfig(
  String apiBaseUrl,
  String gatewayHost,
  int gatewayPort,
  boolean gatewayTls,
  String botUserName,
  String botPassword,
  String provider,
  String deepseekBaseUrl,
  String deepseekApiKey,
  String model,
  String systemPrompt,
  int batchIntervalMs,
  int maxConcurrentStreams
) {

  public static AiBotConfig fromConfigHolder() {
    return new AiBotConfig(
      ConfigHolder.getString("ai.apiBaseUrl", "http://127.0.0.1:8888"),
      ConfigHolder.getString("ai.gatewayHost", "127.0.0.1"),
      ConfigHolder.getInt("ai.gatewayPort", 9000),
      ConfigHolder.getBoolean("ai.gatewayTls", false),
      ConfigHolder.getString("ai.botUserName", ""),
      ConfigHolder.getString("ai.botPassword", ""),
      ConfigHolder.getString("ai.provider", "echo"),
      ConfigHolder.getString("ai.deepseekBaseUrl", "https://api.deepseek.com"),
      ConfigHolder.getString("ai.deepseekApiKey", ""),
      ConfigHolder.getString("ai.model", "deepseek-chat"),
      ConfigHolder.getString("ai.systemPrompt", "你是 Pomelo IM 里的 AI 助手，用简体中文简洁回答，输出使用 Markdown。"),
      ConfigHolder.getInt("ai.batchIntervalMs", 150),
      ConfigHolder.getInt("ai.maxConcurrentStreams", 8));
  }

  /** 校验必填项与 provider 合法性，配置错误直接 fail-fast */
  public void validate() {
    if (botUserName.isEmpty() || botPassword.isEmpty()) {
      throw new IllegalStateException("ai.botUserName / ai.botPassword 必填（conf/config.yaml 或 POMELO_AI_BOT_USER_NAME 等 env）");
    }
    if (!"echo".equals(provider) && !"deepseek".equals(provider)) {
      throw new IllegalStateException("ai.provider 仅支持 echo / deepseek，当前=" + provider);
    }
    if ("deepseek".equals(provider) && deepseekApiKey.isEmpty()) {
      throw new IllegalStateException("provider=deepseek 时 ai.deepseekApiKey 必填（建议 POMELO_AI_DEEPSEEK_API_KEY 注入）");
    }
  }
}
