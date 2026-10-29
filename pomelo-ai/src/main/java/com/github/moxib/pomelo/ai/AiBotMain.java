package com.github.moxib.pomelo.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LLM bot 进程入口（占位骨架）。
 *
 * <p>按 docs/2026-09-03-llm-stream-message-design.md §5.2 的接入形态，bot 是一个
 * 普通账号的独立进程：经现有 WebSocket 网关登录（复用认证/session），收到用户的
 * C2C_NOTIFY（ext 携带预下发的 stream_id）后调用 DeepSeek/GLM 流式 API，把每个
 * 增量按分片类型（kind：思考/正文）与正文格式（msg_type：TEXT/MARKDOWN）经
 * CMD_STREAM_PUBLISH_REQ 上报，最后以 finish + full_text 收尾（服务端落库）。
 *
 * <p>待实现接线（阶段三）：
 * <ol>
 *   <li>网关接入：WebSocket 连接 + AUTH + 心跳/重连（可参考 benchmark 的 ImClient）</li>
 *   <li>DeepSeek / GLM 流式 API 客户端（SSE 解析、reasoning_content/content 分流）</li>
 *   <li>StreamPublishReq 上行（分片合批 ~100-200ms、seq_no 单调、finish 幂等重试）</li>
 *   <li>配置：bot 账号 token、API key、模型名（POMELO_AI_* 环境变量）</li>
 * </ol>
 */
public final class AiBotMain {

  private static final Logger LOG = LoggerFactory.getLogger(AiBotMain.class);

  private AiBotMain() {
  }

  public static void main(String[] args) {
    LOG.info("pomelo-ai bot 进程装配完成，LLM 接入待实现（阶段三）");
  }
}
