package com.github.moxib.pomelo.ai;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.llm.LlmClientFactory;

/**
 * bot 进程配置：统一走 {@link ConfigHolder} + conf/config.yaml 的 `ai:` 段，
 * 环境变量可用 POMELO_ 前缀覆盖（驼峰路径按下划线形态表达，如
 * {@code POMELO_AI_BOT_USER_NAME → ai.botUserName}、{@code POMELO_AI_API_KEY → ai.apiKey}）。
 * <p>
 * 模型接入按**协议格式**而不是供应商划分：主流供应商都给 OpenAI 兼容接口
 *（DeepSeek / GLM / Moonshot / 通义 / Kimi …）或 Anthropic 原生接口（Claude），
 * {@code ai.format} 选择解析与鉴权方式，供应商只是 baseUrl + model 的组合。
 */
public record AiBotConfig(
  String apiBaseUrl,
  String gatewayHost,
  int gatewayPort,
  boolean gatewayTls,
  String botUserName,
  String botPassword,
  String format,
  String baseUrl,
  String apiKey,
  String model,
  String systemPrompt,
  int maxTokens,
  String anthropicVersion,
  int batchIntervalMs,
  int maxConcurrentStreams,
  int historyTurns,
  boolean apiTrustAll,
  boolean gatewayTrustAll
) {

  public static AiBotConfig fromConfigHolder() {
    return new AiBotConfig(
      ConfigHolder.getString("ai.apiBaseUrl", "http://127.0.0.1:8888"),
      ConfigHolder.getString("ai.gatewayHost", "127.0.0.1"),
      ConfigHolder.getInt("ai.gatewayPort", 9000),
      ConfigHolder.getBoolean("ai.gatewayTls", false),
      ConfigHolder.getString("ai.botUserName", ""),
      ConfigHolder.getString("ai.botPassword", ""),
      ConfigHolder.getString("ai.format", "echo"),
      ConfigHolder.getString("ai.baseUrl", "https://api.openai.com/v1"),
      ConfigHolder.getString("ai.apiKey", ""),
      ConfigHolder.getString("ai.model", "gpt-4o-mini"),
      ConfigHolder.getString("ai.systemPrompt", "你是 Pomelo IM 里的 AI 助手，用简体中文简洁回答，输出使用 Markdown。"),
      ConfigHolder.getInt("ai.maxTokens", 2048),
      ConfigHolder.getString("ai.anthropicVersion", "2023-06-01"),
      ConfigHolder.getInt("ai.batchIntervalMs", 150),
      ConfigHolder.getInt("ai.maxConcurrentStreams", 8),
      ConfigHolder.getInt("ai.historyTurns", 6),
      ConfigHolder.getBoolean("ai.apiTrustAll", false),
      ConfigHolder.getBoolean("ai.gatewayTrustAll", false));
  }

  /** 校验必填项与格式合法性，配置错误直接 fail-fast */
  public void validate() {
    if (botUserName.isEmpty() || botPassword.isEmpty()) {
      throw new IllegalStateException("ai.botUserName / ai.botPassword 必填（conf/config.yaml 或 POMELO_AI_BOT_USER_NAME 等 env）");
    }
    if (!isEcho() && !"openai".equals(format) && !"anthropic".equals(format)) {
      throw new IllegalStateException("ai.format 仅支持 openai / anthropic / echo，当前=" + format);
    }
    if (!isEcho() && apiKey.isEmpty()) {
      throw new IllegalStateException("ai.format=" + format + " 时 ai.apiKey 必填（建议 POMELO_AI_API_KEY 注入）");
    }
    if (!isEcho() && baseUrl.isEmpty()) {
      throw new IllegalStateException("ai.format=" + format + " 时 ai.baseUrl 必填");
    }
    if ("anthropic".equals(format) && maxTokens <= 0) {
      throw new IllegalStateException("ai.format=anthropic 时 ai.maxTokens 必须为正（Anthropic 协议必填）");
    }
  }

  public boolean isEcho() {
    return "echo".equals(format);
  }

  /** 供共享工厂构造 LLM 客户端（与 logic-server 代答同一套参数语义） */
  public LlmClientFactory.Settings toLlmSettings() {
    return new LlmClientFactory.Settings(format, baseUrl, apiKey, model,
      systemPrompt, maxTokens, anthropicVersion);
  }
}
