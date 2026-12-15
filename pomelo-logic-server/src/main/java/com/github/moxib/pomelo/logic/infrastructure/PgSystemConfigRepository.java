package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于 PostgreSQL 的系统动态配置仓储。
 */
public class PgSystemConfigRepository implements SystemConfigRepository {

  private static final String SELECT_ALL_SQL =
    "SELECT config_key, config_value FROM im_system_config";

  private static final String UPSERT_SQL = """
    INSERT INTO im_system_config (config_key, config_value, updated_at, updated_by)
    VALUES ($1, $2, NOW(), $3)
    ON CONFLICT (config_key) DO UPDATE SET
      config_value = EXCLUDED.config_value,
      updated_at   = NOW(),
      updated_by   = EXCLUDED.updated_by
    """;

  private final Pool pool;

  public PgSystemConfigRepository(Pool pool) {
    this.pool = pool;
  }

  @Override
  public Future<Map<String, String>> loadAll() {
    return pool.query(SELECT_ALL_SQL).execute().map(rows -> {
      Map<String, String> result = new HashMap<>();
      for (Row row : rows) {
        result.put(row.getString("config_key"), row.getString("config_value"));
      }
      return result;
    });
  }

  @Override
  public Future<Void> upsertAll(Map<String, String> entries, long updatedBy) {
    if (entries == null || entries.isEmpty()) {
      return Future.succeededFuture();
    }
    List<Tuple> batch = new ArrayList<>(entries.size());
    for (var entry : entries.entrySet()) {
      batch.add(Tuple.of(entry.getKey(), entry.getValue(), updatedBy));
    }
    return pool.preparedQuery(UPSERT_SQL).executeBatch(batch).map((Void) null);
  }
}
