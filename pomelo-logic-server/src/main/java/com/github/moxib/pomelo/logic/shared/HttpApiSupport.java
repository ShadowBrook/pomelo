package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.security.JwtTokenParser;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

/**
 * HTTP API 通用响应、参数清洗与 Bearer JWT 鉴权工具。
 */
public final class HttpApiSupport {

  private HttpApiSupport() {}

  public static void ok(RoutingContext ctx, int status, JsonObject data) {
    ctx.response().setStatusCode(status).end(data.put("code", 0).encode());
  }

  public static void fail(RoutingContext ctx, int status, String msg) {
    ctx.response().setStatusCode(status).end(new JsonObject().put("code", status).put("message", msg).encode());
  }

  public static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }

  public static String trimToEmpty(String s) {
    return s == null ? "" : s.trim();
  }

  /**
   * 从 Authorization: Bearer JWT 解析登录用户 id。
   * 身份只取凭证：路径或请求体里的 userId 不可信。
   */
  public static Future<Long> loginUserId(JwtTokenParser jwtParser, String authHeader) {
    if (authHeader == null || !authHeader.startsWith("Bearer ")) {
      return Future.failedFuture("请先登录");
    }
    String token = authHeader.substring(7).trim();
    if (token.isEmpty()) {
      return Future.failedFuture("请先登录");
    }
    return jwtParser.validate(token).compose(claims -> {
      long id = claims != null ? claims.getLong("id", 0L) : 0L;
      if (id <= 0) {
        return Future.failedFuture("登录已过期");
      }
      return Future.succeededFuture(id);
    }, err -> Future.failedFuture("登录已过期"));
  }
}
