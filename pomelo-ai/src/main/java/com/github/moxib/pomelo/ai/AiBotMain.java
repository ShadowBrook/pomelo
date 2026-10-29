package com.github.moxib.pomelo.ai;

import com.github.moxib.pomelo.ai.bot.NotifyHandler;
import com.github.moxib.pomelo.ai.gateway.GatewayClient;
import com.github.moxib.pomelo.ai.llm.EchoLlmClient;
import com.github.moxib.pomelo.ai.llm.LlmClient;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * LLM bot 进程入口。
 * <p>
 * 装配：配置 → Vert.x → GatewayClient（TCP 网关接入：登录/认证/心跳/重连/离线水位）
 * → NotifyHandler（认领带 stream_id 的 C2C_NOTIFY）→ StreamSession（合批上行/收尾）
 * → LlmClient（provider 切换：echo=假流式验收链路，deepseek=真实模型）。
 * 见 docs/2026-09-03-llm-stream-message-design.md §5.2 接入形态。
 */
public final class AiBotMain {

  private static final Logger LOG = LoggerFactory.getLogger(AiBotMain.class);

  private AiBotMain() {
  }

  public static void main(String[] args) {
    AiBotConfig config = AiBotConfig.fromEnv();
    config.validate();
    assemble(config);
    LOG.info("pomelo-ai 启动中（provider={}），Ctrl+C 退出", config.provider());
  }

  static Vertx assemble(AiBotConfig config) {
    Vertx vertx = Vertx.vertx();
    LlmClient llm = createLlm(vertx, config);
    GatewayClient gateway = new GatewayClient(vertx, config);
    NotifyHandler handler = new NotifyHandler(vertx, config, llm,
      gateway::selfId, NotifyHandler.senderThrough(gateway));
    gateway.setPushListener(handler::handle);
    gateway.start()
      .onFailure(e -> {
        LOG.error("pomelo-ai 启动失败: {}", e.getMessage(), e);
        gateway.shutdown();
        llm.close();
        vertx.close();
        System.exit(1);
      });
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      gateway.shutdown();
      llm.close();
      CountDownLatch latch = new CountDownLatch(1);
      vertx.close().onComplete(ar -> latch.countDown());
      try {
        latch.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    }));
    return vertx;
  }

  private static LlmClient createLlm(Vertx vertx, AiBotConfig config) {
    return switch (config.provider()) {
      case "echo" -> new EchoLlmClient(vertx);
      case "deepseek" -> throw new UnsupportedOperationException(
        "DeepSeekClient 随下一提交接入；当前请 POMELO_AI_PROVIDER=echo");
      default -> throw new IllegalStateException("未知 provider: " + config.provider());
    };
  }
}
