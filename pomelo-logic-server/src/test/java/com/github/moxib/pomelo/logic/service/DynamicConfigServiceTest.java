package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.logic.infrastructure.ObjectPresigner;
import com.github.moxib.pomelo.logic.infrastructure.ReloadableObjectPresigner;
import com.github.moxib.pomelo.logic.infrastructure.SystemConfigRepository;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(VertxExtension.class)
class DynamicConfigServiceTest {

  private static final class InMemorySystemConfigRepository implements SystemConfigRepository {
    private final Map<String, String> store = new ConcurrentHashMap<>();

    @Override
    public Future<Map<String, String>> loadAll() {
      return Future.succeededFuture(Map.copyOf(store));
    }

    @Override
    public Future<Void> upsertAll(Map<String, String> entries, long updatedBy) {
      store.putAll(entries);
      return Future.succeededFuture();
    }
  }

  @Test
  void adminWhitelistCheckRespectsCommaSeparatedIds() {
    assertTrue(DynamicConfigService.isAdmin(1001L, "1001, 2002"));
    assertTrue(DynamicConfigService.isAdmin(2002L, "1001, 2002"));
    assertFalse(DynamicConfigService.isAdmin(3003L, "1001, 2002"));
    assertFalse(DynamicConfigService.isAdmin(1001L, ""));
  }

  @Test
  void updateAiAndOssPersistKeepBlankSecretsAndPublishEventBus(Vertx vertx, VertxTestContext ctx) {
    var repo = new InMemorySystemConfigRepository();
    var service = new DynamicConfigService(vertx, repo);
    List<String> scopes = new ArrayList<>();

    vertx.eventBus().<JsonObject>consumer(DynamicConfigService.RELOAD_EVENT_ADDRESS, msg -> {
      scopes.add(msg.body().getString("scope"));
    });

    service.updateAiConfig(new JsonObject()
        .put("format", "openai")
        .put("baseUrl", "https://api.deepseek.com")
        .put("apiKey", "sk-secret-123456")
        .put("model", "deepseek-chat")
        .put("maxTokens", 4096)
        .put("botUserIds", "9001, 9002"), 1001L)
      .compose(view -> {
        assertEquals("****3456", view.getJsonObject("ai").getString("apiKeyMasked"));
        assertTrue(view.getJsonObject("ai").getBoolean("hasApiKey"));
        // 留空 apiKey 更新时应保留原密钥
        return service.updateAiConfig(new JsonObject()
          .put("format", "openai")
          .put("baseUrl", "https://api.deepseek.com")
          .put("apiKey", "")
          .put("model", "deepseek-reasoner")
          .put("maxTokens", 8192), 1001L);
      })
      .compose(view -> {
        assertEquals("sk-secret-123456", service.effectiveAiConfig().apiKey());
        assertEquals("deepseek-reasoner", service.effectiveAiConfig().model());
        return service.updateOssConfig(new JsonObject()
          .put("endpoint", "http://10.0.0.8:9000")
          .put("publicEndpoint", "https://oss.example.com")
          .put("bucket", "pomelo-media")
          .put("accessKey", "ak-prod")
          .put("secretKey", "sk-prod-9876")
          .put("putUrlTtlSeconds", 300)
          .put("getUrlTtlSeconds", 3600), 1001L);
      })
      .compose(view -> {
        assertEquals("****9876", view.getJsonObject("oss").getString("secretKeyMasked"));
        assertTrue(view.getJsonObject("oss").getBoolean("hasSecretKey"));
        return service.updateOssConfig(new JsonObject()
          .put("endpoint", "http://10.0.0.9:9000")
          .put("publicEndpoint", "https://oss2.example.com")
          .put("bucket", "pomelo-media")
          .put("accessKey", "ak-prod")
          .put("secretKey", ""), 1001L);
      })
      .onComplete(ctx.succeeding(view -> {
        assertEquals("http://10.0.0.9:9000", view.getJsonObject("oss").getString("endpoint"));
        assertEquals("****9876", view.getJsonObject("oss").getString("secretKeyMasked"));
        vertx.setTimer(50, t -> {
          assertTrue(scopes.contains(DynamicConfigService.SCOPE_AI));
          assertTrue(scopes.contains(DynamicConfigService.SCOPE_OSS));
          ctx.completeNow();
        });
      }));
  }

  @Test
  void reloadablePresignerSwapsDelegateAtomically() {
    var holder = new ReloadableObjectPresigner(new ObjectPresigner() {
      @Override
      public String presignPut(String objectKey, String contentType) { return "v1-put:" + objectKey; }
      @Override
      public String presignGet(String objectKey) { return "v1-get:" + objectKey; }
    });
    assertEquals("v1-get:a.png", holder.presignGet("a.png"));
    holder.reload(new ObjectPresigner() {
      @Override
      public String presignPut(String objectKey, String contentType) { return "v2-put:" + objectKey; }
      @Override
      public String presignGet(String objectKey) { return "v2-get:" + objectKey; }
    });
    assertEquals("v2-put:a.png", holder.presignPut("a.png", "image/png"));
    assertEquals("v2-get:a.png", holder.presignGet("a.png"));
  }
}
