package com.github.moxib.pomelo.logic.moderation;

import io.vertx.core.Future;

import java.util.List;

/**
 * 安全合规仓储：用户封禁、举报记录与管理端操作审计日志。
 */
public interface ModerationRepository {

  /** 生效中的封禁记录（bannedUntil == -1 表示永久封禁） */
  record BanInfo(long userId, long bannedUntil, String reason) {
    public boolean isPermanent() {
      return bannedUntil < 0;
    }

    public boolean isActive(long nowMs) {
      return bannedUntil < 0 || bannedUntil > nowMs;
    }
  }

  record ReportRecord(
    long id,
    long reporterId,
    int targetType,
    long targetId,
    String reason,
    int status,
    Long handledBy,
    String handleNote,
    long createdAt,
    long updatedAt
  ) {}

  record AuditLogRecord(
    long id,
    long adminId,
    String action,
    String targetType,
    String targetId,
    String detail,
    String clientIp,
    long createdAt
  ) {}

  Future<BanInfo> findActiveBan(long userId, long nowMs);

  Future<Void> banUser(long userId, long bannedUntil, String reason, long nowMs);

  Future<Void> unbanUser(long userId, long nowMs);

  Future<Void> createReport(long id, long reporterId, int targetType, long targetId, String reason, long nowMs);

  Future<List<ReportRecord>> listReports(Integer status, int limit, int offset);

  Future<Boolean> handleReport(long reportId, int status, long adminId, String note, long nowMs);

  Future<Void> insertAuditLog(
    long id,
    long adminId,
    String action,
    String targetType,
    String targetId,
    String detail,
    String clientIp,
    long nowMs
  );

  Future<List<AuditLogRecord>> listAuditLogs(int limit, int offset);
}
