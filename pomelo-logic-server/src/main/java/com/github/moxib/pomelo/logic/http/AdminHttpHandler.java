package com.github.moxib.pomelo.logic.http;

import com.github.moxib.pomelo.config.JwtTokenParser;
import com.github.moxib.pomelo.logic.service.DynamicConfigService;
import io.vertx.core.Handler;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

import static com.github.moxib.pomelo.logic.http.HttpApiSupport.fail;
import static com.github.moxib.pomelo.logic.http.HttpApiSupport.loginUserId;
import static com.github.moxib.pomelo.logic.http.HttpApiSupport.ok;

/**
 * 管理端动态配置与 AI 运行时配置 HTTP 处理器。
 */
public class AdminHttpHandler {

  private final JwtTokenParser jwtParser;
  private final DynamicConfigService dynamicConfig;

  public AdminHttpHandler(JwtTokenParser jwtParser, DynamicConfigService dynamicConfig) {
    this.jwtParser = jwtParser;
    this.dynamicConfig = dynamicConfig;
  }

  public void mount(Router router) {
    router.get("/api/admin/config").handler(this::getConfig);
    router.put("/api/admin/config/ai").handler(this::updateAiConfig);
    router.put("/api/admin/config/oss").handler(this::updateOssConfig);
    router.post("/api/admin/config/oss/test").handler(this::testOssConfig);
    router.get("/api/ai/runtime-config").handler(this::aiRuntimeConfig);
  }

  private void getConfig(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> ok(ctx, 200, dynamicConfig.getAdminView()));
  }

  private void updateAiConfig(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> dynamicConfig.updateAiConfig(ctx.body().asJsonObject(), adminId)
      .onSuccess(view -> ok(ctx, 200, view))
      .onFailure(e -> fail(ctx, e instanceof IllegalArgumentException ? 400 : 500, e.getMessage())));
  }

  private void updateOssConfig(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> dynamicConfig.updateOssConfig(ctx.body().asJsonObject(), adminId)
      .onSuccess(view -> ok(ctx, 200, view))
      .onFailure(e -> fail(ctx, e instanceof IllegalArgumentException ? 400 : 500, e.getMessage())));
  }

  private void testOssConfig(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> dynamicConfig.testOssConnection(ctx.body().asJsonObject())
      .onSuccess(res -> ok(ctx, 200, res))
      .onFailure(e -> {
        int status = e instanceof IllegalArgumentException ? 400 : 502;
        fail(ctx, status, "OSS 连通性测试失败: " + e.getMessage());
      }));
  }

  private void aiRuntimeConfig(RoutingContext ctx) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(uid -> {
        if (!dynamicConfig.effectiveStreamConfig().isBot(uid)) {
          fail(ctx, 403, "仅允许 AI Bot 账号访问");
          return;
        }
        ok(ctx, 200, dynamicConfig.getBotRuntimeView());
      })
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void requireAdmin(RoutingContext ctx, Handler<Long> action) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(uid -> {
        if (!DynamicConfigService.isAdmin(uid)) {
          fail(ctx, 403, "无管理员权限");
          return;
        }
        action.handle(uid);
      })
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }
}
