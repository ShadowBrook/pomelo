package com.github.moxib.pomelo.logic.moderation;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于 PostgreSQL 的安全合规仓储实现（im_user 封禁列 / im_report / im_admin_audit_log）。
 */
public class PgModerationRepository implements ModerationRepository {

  private static final String FIND_BAN_SQL = """
    SELECT id, banned_until, ban_reason FROM im_user WHERE id = $1
    """;

  private static final String UPDATE_BAN_SQL = """
    UPDATE im_user SET banned_until = $1, ban_reason = $2, updated_at = $3 WHERE id = $4
    """;

  private static final String INSERT_REPORT_SQL = """
    INSERT INTO im_report (id, reporter_id, target_type, target_id, reason, status, created_at, updated_at)
    VALUES ($1, $2, $3, $4, $5, 0, $6, $6)
    """;

  private static final String LIST_REPORTS_ALL_SQL = """
    SELECT id, reporter_id, target_type, target_id, reason, status, handled_by, handle_note, created_at, updated_at
    FROM im_report ORDER BY created_at DESC LIMIT $1 OFFSET $2
    """;

  private static final String LIST_REPORTS_BY_STATUS_SQL = """
    SELECT id, reporter_id, target_type, target_id, reason, status, handled_by, handle_note, created_at, updated_at
    FROM im_report WHERE status = $1 ORDER BY created_at DESC LIMIT $2 OFFSET $3
    """;

  private static final String HANDLE_REPORT_SQL = """
    UPDATE im_report SET status = $1, handled_by = $2, handle_note = $3, updated_at = $4
    WHERE id = $5 AND status = 0
    """;

  private static final String INSERT_AUDIT_SQL = """
    INSERT INTO im_admin_audit_log (id, admin_id, action, target_type, target_id, detail, client_ip, created_at)
    VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
    """;

  private static final String LIST_AUDIT_SQL = """
    SELECT id, admin_id, action, target_type, target_id, detail, client_ip, created_at
    FROM im_admin_audit_log ORDER BY created_at DESC LIMIT $1 OFFSET $2
    """;

  private final Pool pool;

  public PgModerationRepository(Pool pool) {
    this.pool = pool;
  }

  @Override
  public Future<BanInfo> findActiveBan(long userId, long nowMs) {
    return pool.preparedQuery(FIND_BAN_SQL).execute(Tuple.of(userId)).map(rows -> {
      if (rows.size() == 0) {
        return null;
      }
      Row r = rows.iterator().next();
      Long until = r.getLong("banned_until");
      if (until == null || until == 0L) {
        return null;
      }
      BanInfo info = new BanInfo(userId, until, r.getString("ban_reason"));
      return info.isActive(nowMs) ? info : null;
    });
  }

  @Override
  public Future<Void> banUser(long userId, long bannedUntil, String reason, long nowMs) {
    String safeReason = reason == null ? "" : reason;
    return pool.preparedQuery(UPDATE_BAN_SQL)
      .execute(Tuple.of(bannedUntil, safeReason, nowMs, userId))
      .mapEmpty();
  }

  @Override
  public Future<Void> unbanUser(long userId, long nowMs) {
    return banUser(userId, 0L, "", nowMs);
  }

  @Override
  public Future<Void> createReport(long id, long reporterId, int targetType, long targetId, String reason, long nowMs) {
    return pool.preparedQuery(INSERT_REPORT_SQL)
      .execute(Tuple.of(id, reporterId, targetType, targetId, reason, nowMs))
      .mapEmpty();
  }

  @Override
  public Future<List<ReportRecord>> listReports(Integer status, int limit, int offset) {
    Future<RowSet<Row>> query = status == null
      ? pool.preparedQuery(LIST_REPORTS_ALL_SQL).execute(Tuple.of(limit, offset))
      : pool.preparedQuery(LIST_REPORTS_BY_STATUS_SQL).execute(Tuple.of(status, limit, offset));
    return query.map(rows -> {
      List<ReportRecord> list = new ArrayList<>();
      for (Row r : rows) {
        list.add(new ReportRecord(
          r.getLong("id"),
          r.getLong("reporter_id"),
          r.getInteger("target_type"),
          r.getLong("target_id"),
          r.getString("reason"),
          r.getInteger("status"),
          r.getLong("handled_by"),
          r.getString("handle_note"),
          r.getLong("created_at"),
          r.getLong("updated_at")
        ));
      }
      return list;
    });
  }

  @Override
  public Future<Boolean> handleReport(long reportId, int status, long adminId, String note, long nowMs) {
    String safeNote = note == null ? "" : note;
    return pool.preparedQuery(HANDLE_REPORT_SQL)
      .execute(Tuple.of(status, adminId, safeNote, nowMs, reportId))
      .map(rows -> rows.rowCount() > 0);
  }

  @Override
  public Future<Void> insertAuditLog(
      long id,
      long adminId,
      String action,
      String targetType,
      String targetId,
      String detail,
      String clientIp,
      long nowMs) {
    return pool.preparedQuery(INSERT_AUDIT_SQL)
      .execute(Tuple.of(
        id,
        adminId,
        action,
        targetType,
        targetId == null ? "" : targetId,
        detail == null ? "" : detail,
        clientIp == null ? "" : clientIp,
        nowMs))
      .mapEmpty();
  }

  @Override
  public Future<List<AuditLogRecord>> listAuditLogs(int limit, int offset) {
    return pool.preparedQuery(LIST_AUDIT_SQL).execute(Tuple.of(limit, offset)).map(rows -> {
      List<AuditLogRecord> list = new ArrayList<>();
      for (Row r : rows) {
        list.add(new AuditLogRecord(
          r.getLong("id"),
          r.getLong("admin_id"),
          r.getString("action"),
          r.getString("target_type"),
          r.getString("target_id"),
          r.getString("detail"),
          r.getString("client_ip"),
          r.getLong("created_at")
        ));
      }
      return list;
    });
  }
}
