package com.github.moxib.pomelo.logic.infrastructure;

import com.github.moxib.pomelo.logic.model.StreamExpectation;
import io.vertx.core.Future;

/**
 * 流式回复运行态存储（Redis）。
 * 键：stream:expect:{streamId}（预期流登记，绑定 bot 与目标用户，带 TTL）。
 * 流收尾落库或作废后登记被清理；TTL 过期未收尾即流作废（不落库）。
 */
public interface StreamStateStore {

  /** 流认领方标识：独立 bot 进程 */
  String OWNER_BOT = "bot";
  /** 流认领方标识：logic-server 离线代答 */
  String OWNER_SERVER = "server";

  /** 流归属原子认领结果 */
  enum ClaimResult {
    /** 认领成功（首次认领或已归属同一方，幂等） */
    CLAIMED,
    /** 已被另一方认领，当前调用方必须放弃处理以避免双路回复 */
    CONFLICT,
    /** 流不存在或已过期 */
    NOT_FOUND
  }

  /** 登记预期流（重复登记覆盖，重新计时 TTL） */
  Future<Void> register(long streamId, long botId, long recipientId, long ttlMs);

  /** 查询预期流；不存在或已过期返回 null */
  Future<StreamExpectation> get(long streamId);

  /** 原子认领流归属（bot 与服务端代答互斥） */
  Future<ClaimResult> tryClaim(long streamId, String owner);

  /** 累计流正文字节数并续期 TTL，返回累计值；流不存在（含 TTL 过期）返回 -1 */
  Future<Long> addBytes(long streamId, int bytes, long ttlMs);

  /** 流终态（finish 落库 / 累计超限作废）后清理登记 */
  Future<Void> clear(long streamId);
}
