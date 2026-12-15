package com.github.moxib.pomelo.ai;

import com.github.moxib.pomelo.ai.bot.NotifyHandler;
import com.github.moxib.pomelo.ai.gateway.GatewayClient;
import com.github.moxib.pomelo.llm.LlmClient;
import com.github.moxib.pomelo.llm.LlmClientFactory;
import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * LLM bot 进程入口。
 * <p>
 * 装配：配置 → Vert.x → GatewayClient（TCP 网关接入：登录/认证/心跳/重连/离线水位）
 * → NotifyHandler（认领带 stream_id 的 C2C_NOTIFY）→ StreamSession（合批上行/收尾）
 * → LlmClient（format 选择协议：openai / anthropic / echo，供应商只是 baseUrl+model 组合）。
 * 见 docs/2026-09-03-llm-stream-message-design.md §5.2 接入形态。
 */
public final class AiBotMain {

  private static final Logger LOG = LoggerFactory.getLogger(AiBotMain.class);

  private AiBotMain() {
  }

  public static void main(String[] args) {
    Vertx vertx = Vertx.vertx();
    ConfigHolder.load(vertx)
      .onFailure(e -> {
        LOG.error("配置加载失败: {}", e.getMessage(), e);
        System.exit(1);
      })
      .onSuccess(v -> {
        try {
          AiBotConfig config = AiBotConfig.fromConfigHolder();
          config.validate();
          assemble(vertx, config);
          LOG.info("pomelo-ai 启动中（format={} model={}），Ctrl+C 退出", config.format(), config.model());
        } catch (Throwable e) {
          // 必须捕获 Throwable 并显式退出：onSuccess 回调里抛出只进 Future（无人观察即静默），
          // 而 Vert.x 事件循环是非守护线程——异常被吞后进程既不启动也不退出（挂死）。
          // Error（如类路径缺 pomelo-common 新类）同样要走到这里。
          LOG.error("pomelo-ai 启动失败: {}", e.toString(), e);
          System.exit(1);
        }
      });
  }

  private static final long CONFIG_SYNC_INTERVAL_MS = 30_000L;

  static Vertx assemble(Vertx vertx, AiBotConfig config) {
    AtomicReference<LlmClientFactory.Settings> currentSettings = new AtomicReference<>(config.toLlmSettings());
    LlmClient initialLlm = createLlm(vertx, config);
    GatewayClient gateway = new GatewayClient(vertx, config);
    NotifyHandler handler = new NotifyHandler(vertx, config, initialLlm,
      gateway::selfId, NotifyHandler.senderThrough(gateway));
    gateway.setPushListener(handler::handle);

    Runnable syncConfig = () -> gateway.fetchRuntimeAiConfig()
      .onSuccess(body -> {
        LlmClientFactory.Settings prev = currentSettings.get();
        LlmClientFactory.Settings next = mergeSettings(prev, body);
        if (!next.equals(prev)) {
          LlmClient nextLlm = LlmClientFactory.create(vertx, next);
          currentSettings.set(next);
          handler.reloadLlm(nextLlm);
          LOG.info("pomelo-ai 运行时配置已热更新: format={} model={}", next.format(), next.model());
        }
      })
      .onFailure(err -> LOG.debug("同步运行时 AI 配置跳过: {}", err.getMessage()));

    long syncTimerId = vertx.setPeriodic(CONFIG_SYNC_INTERVAL_MS, id -> syncConfig.run());
    gateway.start()
      .onSuccess(v -> syncConfig.run())
      .onFailure(e -> {
        LOG.error("pomelo-ai 启动失败: {}", e.getMessage(), e);
        vertx.cancelTimer(syncTimerId);
        gateway.shutdown();
        handler.currentLlm().close();
        vertx.close();
        System.exit(1);
      });
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      vertx.cancelTimer(syncTimerId);
      gateway.shutdown();
      handler.currentLlm().close();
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

  private static LlmClientFactory.Settings mergeSettings(LlmClientFactory.Settings base, JsonObject body) {
    if (body == null) {
      return base;
    }
    return new LlmClientFactory.Settings(
      body.getString("format", base.format()),
      body.getString("baseUrl", base.baseUrl()),
      body.getString("apiKey", base.apiKey()),
      body.getString("model", base.model()),
      body.getString("systemPrompt", base.systemPrompt()),
      body.getInteger("maxTokens", base.maxTokens()),
      body.getString("anthropicVersion", base.anthropicVersion())
    );
  }

  private static LlmClient createLlm(Vertx vertx, AiBotConfig config) {
    return LlmClientFactory.create(vertx, config.toLlmSettings());
  }
}
