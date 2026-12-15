package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;

import java.util.Map;

/**
 * 系统动态配置仓储（对应 im_system_config 表）。
 */
public interface SystemConfigRepository {

  /** 加载全部动态配置键值对 */
  Future<Map<String, String>> loadAll();

  /** 批量写入或更新配置键值对 */
  Future<Void> upsertAll(Map<String, String> entries, long updatedBy);
}
