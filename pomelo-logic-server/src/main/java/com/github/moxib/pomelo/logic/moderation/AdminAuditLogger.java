package com.github.moxib.pomelo.logic.moderation;

import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 管理端操作审计日志异步写入辅助类。
 * 写入失败仅记录告警日志，不阻塞或回滚已成功的管理操作。
 */
public final class AdminAuditLogger {

  private static final Logger LOG = LoggerFactory.getLogger(AdminAuditLogger.class);

  private final ModerationRepository repo;
  private final SnowflakeIdGenerator snowflake;

  public AdminAuditLogger(ModerationRepository repo, SnowflakeIdGenerator snowflake) {
    this.repo = repo;
    this.snowflake = snowflake;
  }

  public void record(long adminId, String action, String targetType, String targetId, JsonObject detail, String clientIp) {
    if (repo == null || snowflake == null) {
      return;
    }
    long id = snowflake.nextId();
    long now = System.currentTimeMillis();
    String json = detail == null ? "{}" : detail.encode();
    repo.insertAuditLog(id, adminId, action, targetType, targetId, json, clientIp, now)
      .onFailure(e -> LOG.warn("写入管理端审计日志失败 action={} adminId={}: {}", action, adminId, e.getMessage()));
  }
}
