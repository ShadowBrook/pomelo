package com.github.moxib.pomelo.ai;

import java.util.Map;

/**
 * bot 进程配置：全部经 POMELO_AI_* 环境变量注入，不进仓库。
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

  private static final Map<String, String> ENV = System.getenv();

  public static AiBotConfig fromEnv() {
    return new AiBotConfig(
      env("POMELO_AI_API_BASE", "http://127.0.0.1:8888"),
      env("POMELO_AI_GATEWAY_HOST", "127.0.0.1"),
      Integer.parseInt(env("POMELO_AI_GATEWAY_PORT", "9000")),
      Boolean.parseBoolean(env("POMELO_AI_GATEWAY_TLS", "false")),
      env("POMELO_AI_BOT_USER", ""),
      env("POMELO_AI_BOT_PASSWORD", ""),
      env("POMELO_AI_PROVIDER", "echo"),
      env("POMELO_AI_DEEPSEEK_BASE_URL", "https://api.deepseek.com"),
      env("POMELO_AI_DEEPSEEK_API_KEY", ""),
      env("POMELO_AI_MODEL", "deepseek-chat"),
      env("POMELO_AI_SYSTEM_PROMPT", "你是 Pomelo IM 里的 AI 助手，用简体中文简洁回答，输出使用 Markdown。"),
      Integer.parseInt(env("POMELO_AI_BATCH_MS", "150")),
      Integer.parseInt(env("POMELO_AI_MAX_STREAMS", "8")));
  }

  /** 校验必填项与 provider 合法性，配置错误直接 fail-fast */
  public void validate() {
    if (botUserName.isEmpty() || botPassword.isEmpty()) {
      throw new IllegalStateException("POMELO_AI_BOT_USER / POMELO_AI_BOT_PASSWORD 必填");
    }
    if (!"echo".equals(provider) && !"deepseek".equals(provider)) {
      throw new IllegalStateException("POMELO_AI_PROVIDER 仅支持 echo / deepseek，当前=" + provider);
    }
    if ("deepseek".equals(provider) && deepseekApiKey.isEmpty()) {
      throw new IllegalStateException("provider=deepseek 时 POMELO_AI_DEEPSEEK_API_KEY 必填");
    }
  }

  private static String env(String key, String def) {
    String v = ENV.get(key);
    return v == null || v.isEmpty() ? def : v;
  }
}
