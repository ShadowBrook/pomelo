package com.github.moxib.pomelo.logic.moderation;

import com.github.moxib.pomelo.common.ClientIpUtil;
import com.github.moxib.pomelo.logic.admin.DynamicConfigService;
import com.github.moxib.pomelo.logic.auth.TokenService;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import com.github.moxib.pomelo.security.JwtTokenParser;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.fail;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.isBlank;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.loginUserId;
import static com.github.moxib.pomelo.logic.shared.HttpApiSupport.ok;

/**
 * 举报、用户封禁与管理端操作审计日志 HTTP 处理器。
 */
public class ModerationHttpHandler {

  private static final int MAX_PAGE_LIMIT = 200;

  private final Vertx vertx;
  private final JwtTokenParser jwtParser;
  private final ModerationRepository repo;
  private final SnowflakeIdGenerator snowflake;
  private final SessionRouteTable routeTable;
  private final AdminAuditLogger audit;

  public ModerationHttpHandler(
      Vertx vertx,
      JwtTokenParser jwtParser,
      ModerationRepository repo,
      SnowflakeIdGenerator snowflake,
      SessionRouteTable routeTable,
      AdminAuditLogger audit) {
    this.vertx = vertx;
    this.jwtParser = jwtParser;
    this.repo = repo;
    this.snowflake = snowflake;
    this.routeTable = routeTable;
    this.audit = audit;
  }

  public void mount(Router router) {
    router.post("/api/report").handler(this::createReport);
    router.get("/api/admin/reports").handler(this::listReports);
    router.post("/api/admin/reports/:id/handle").handler(this::handleReport);
    router.post("/api/admin/users/:userId/ban").handler(this::banUser);
    router.post("/api/admin/users/:userId/unban").handler(this::unbanUser);
    router.get("/api/admin/audit-logs").handler(this::listAuditLogs);
  }

  private void createReport(RoutingContext ctx) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(reporterId -> {
        JsonObject body = ctx.body().asJsonObject();
        if (body == null) {
          fail(ctx, 400, "请求体不能为空");
          return;
        }
        Integer targetType = body.getInteger("targetType");
        Long targetId = body.getLong("targetId");
        String reason = body.getString("reason", "").trim();
        if (targetType == null || targetType < 1 || targetType > 4) {
          fail(ctx, 400, "targetType 必须在 1~4 之间（1=用户,2=单聊消息,3=群聊消息,4=群组）");
          return;
        }
        if (targetId == null || targetId <= 0) {
          fail(ctx, 400, "targetId 无效");
          return;
        }
        if (isBlank(reason) || reason.length() > 512) {
          fail(ctx, 400, "举报原因不能为空且不超过 512 字");
          return;
        }
        long id = snowflake.nextId();
        long now = System.currentTimeMillis();
        repo.createReport(id, reporterId, targetType, targetId, reason, now)
          .onSuccess(v -> ok(ctx, 201, new JsonObject().put("id", String.valueOf(id))))
          .onFailure(e -> fail(ctx, 500, "提交举报失败"));
      })
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void listReports(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> {
      Integer status = parseOptionalInt(ctx.queryParams().get("status"));
      int limit = clampLimit(parseOptionalInt(ctx.queryParams().get("limit")));
      int offset = Math.max(0, defaultZero(parseOptionalInt(ctx.queryParams().get("offset"))));
      repo.listReports(status, limit, offset)
        .onSuccess(list -> {
          JsonArray items = new JsonArray();
          for (ModerationRepository.ReportRecord r : list) {
            items.add(new JsonObject()
              .put("id", String.valueOf(r.id()))
              .put("reporterId", String.valueOf(r.reporterId()))
              .put("targetType", r.targetType())
              .put("targetId", String.valueOf(r.targetId()))
              .put("reason", r.reason())
              .put("status", r.status())
              .put("handledBy", r.handledBy() == null ? null : String.valueOf(r.handledBy()))
              .put("handleNote", r.handleNote())
              .put("createdAt", r.createdAt())
              .put("updatedAt", r.updatedAt()));
          }
          ok(ctx, 200, new JsonObject().put("items", items));
        })
        .onFailure(e -> fail(ctx, 500, "查询举报列表失败"));
    });
  }

  private void handleReport(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> {
      long reportId = parseLongParam(ctx.pathParam("id"));
      if (reportId <= 0) {
        fail(ctx, 400, "无效的举报 ID");
        return;
      }
      JsonObject body = ctx.body().asJsonObject();
      Integer status = body == null ? null : body.getInteger("status");
      String note = body == null ? "" : body.getString("note", "").trim();
      if (status == null || (status != 1 && status != 2)) {
        fail(ctx, 400, "status 仅支持 1（已处理）或 2（已驳回）");
        return;
      }
      repo.handleReport(reportId, status, adminId, note, System.currentTimeMillis())
        .onSuccess(updated -> {
          if (!updated) {
            fail(ctx, 404, "举报不存在或已处理");
            return;
          }
          audit.record(adminId, "HANDLE_REPORT", "report", String.valueOf(reportId),
            new JsonObject().put("status", status).put("note", note), ClientIpUtil.resolve(ctx.request()));
          ok(ctx, 200, new JsonObject().put("message", "已处理"));
        })
        .onFailure(e -> fail(ctx, 500, "处理举报失败"));
    });
  }

  private void banUser(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> {
      long userId = parseLongParam(ctx.pathParam("userId"));
      if (userId <= 0) {
        fail(ctx, 400, "无效的 userId");
        return;
      }
      if (userId == adminId) {
        fail(ctx, 400, "不能封禁当前管理员账号");
        return;
      }
      JsonObject body = ctx.body().asJsonObject();
      long durationSec = body == null ? -1L : body.getLong("durationSeconds", -1L);
      String reason = body == null ? "" : body.getString("reason", "").trim();
      long now = System.currentTimeMillis();
      long bannedUntil = durationSec < 0 ? -1L : now + Math.max(60L, durationSec) * 1000L;
      repo.banUser(userId, bannedUntil, reason, now)
        .onSuccess(v -> {
          TokenService.get(vertx).revokeUserTokensBeforeNow(userId);
          kickOnlineUser(String.valueOf(userId), reason.isEmpty() ? "账号已被封禁" : "账号已被封禁：" + reason);
          audit.record(adminId, "BAN_USER", "user", String.valueOf(userId),
            new JsonObject().put("bannedUntil", bannedUntil).put("reason", reason),
            ClientIpUtil.resolve(ctx.request()));
          ok(ctx, 200, new JsonObject().put("userId", String.valueOf(userId)).put("bannedUntil", bannedUntil));
        })
        .onFailure(e -> fail(ctx, 500, "封禁用户失败"));
    });
  }

  private void unbanUser(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> {
      long userId = parseLongParam(ctx.pathParam("userId"));
      if (userId <= 0) {
        fail(ctx, 400, "无效的 userId");
        return;
      }
      repo.unbanUser(userId, System.currentTimeMillis())
        .onSuccess(v -> {
          audit.record(adminId, "UNBAN_USER", "user", String.valueOf(userId),
            new JsonObject(), ClientIpUtil.resolve(ctx.request()));
          ok(ctx, 200, new JsonObject().put("userId", String.valueOf(userId)));
        })
        .onFailure(e -> fail(ctx, 500, "解封用户失败"));
    });
  }

  private void listAuditLogs(RoutingContext ctx) {
    requireAdmin(ctx, adminId -> {
      int limit = clampLimit(parseOptionalInt(ctx.queryParams().get("limit")));
      int offset = Math.max(0, defaultZero(parseOptionalInt(ctx.queryParams().get("offset"))));
      repo.listAuditLogs(limit, offset)
        .onSuccess(list -> {
          JsonArray items = new JsonArray();
          for (ModerationRepository.AuditLogRecord r : list) {
            items.add(new JsonObject()
              .put("id", String.valueOf(r.id()))
              .put("adminId", String.valueOf(r.adminId()))
              .put("action", r.action())
              .put("targetType", r.targetType())
              .put("targetId", r.targetId())
              .put("detail", r.detail())
              .put("clientIp", r.clientIp())
              .put("createdAt", r.createdAt()));
          }
          ok(ctx, 200, new JsonObject().put("items", items));
        })
        .onFailure(e -> fail(ctx, 500, "查询审计日志失败"));
    });
  }

  private void kickOnlineUser(String userId, String reason) {
    if (routeTable == null || !routeTable.isRoutingAvailable()) {
      return;
    }
    routeTable.resolveAll(userId).onSuccess(routes -> {
      if (routes == null || routes.isEmpty()) {
        return;
      }
      routes.forEach((platform, nodeId) -> vertx.eventBus().send("gateway.kick." + nodeId,
        new JsonObject().put("userId", userId).put("platform", platform).put("reason", reason)));
    });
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

  private static Integer parseOptionalInt(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return Integer.parseInt(raw.trim());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static long parseLongParam(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1L;
    }
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException e) {
      return -1L;
    }
  }

  private static int clampLimit(Integer raw) {
    if (raw == null || raw <= 0) {
      return 50;
    }
    return Math.min(raw, MAX_PAGE_LIMIT);
  }

  private static int defaultZero(Integer raw) {
    return raw == null ? 0 : raw;
  }
}
