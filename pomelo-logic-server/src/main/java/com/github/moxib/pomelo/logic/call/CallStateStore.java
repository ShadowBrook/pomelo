package com.github.moxib.pomelo.logic.call;

import com.github.moxib.pomelo.logic.model.CallSession;
import io.vertx.core.Future;

import java.util.List;

/**
 * 通话运行态存储（Redis）。
 * 忙键用于忙线判定与会话权威性；room 反查键供 LiveKit webhook 兜底定位会话；
 * 延迟截止集合（deadlines）供多节点场景下的振铃/通话超时兜底恢复。
 */
public interface CallStateStore {

  /** 原子占位：该用户已在通话/振铃中返回 false（SET NX） */
  Future<Boolean> tryMarkBusy(long userId, String callId, long ttlMs);

  Future<Void> clearBusy(long userId);

  /** 该用户当前占用的 callId；无则 null */
  Future<String> getActiveCall(long userId);

  Future<Void> saveSession(CallSession session, long ttlMs);

  /**
   * 基于版本号的 CAS 写入：仅当当前存储会话存在且 version == expectedVersion 时更新。
   * 用于防止多节点并发 accept/reject 时发生读-改-写丢更新。
   */
  Future<Boolean> compareAndSaveSession(CallSession session, long expectedVersion, long ttlMs);

  /** 不存在或已过期返回 null */
  Future<CallSession> getSession(String callId);

  /** 删除会话；返回 true 表示确实删除了本次会话（用于并发收尾幂等去重） */
  Future<Boolean> deleteSession(String callId);

  Future<Void> bindRoom(String room, String callId, long ttlMs);

  /** room → callId；不存在返回 null */
  Future<String> resolveRoom(String room);

  /** 登记跨节点超时截止点（member 格式由实现或调用方约定，score 为 deadlineEpochMs） */
  default Future<Void> scheduleDeadline(String callId, int reason, long deadlineEpochMs) {
    return Future.succeededFuture();
  }

  /** 移除通话的跨节点超时截止点 */
  default Future<Void> clearDeadline(String callId) {
    return Future.succeededFuture();
  }

  /** 拉取到期但尚未清理的超时条目（返回 "callId:reason"） */
  default Future<List<String>> pollDueDeadlines(long nowEpochMs, int limit) {
    return Future.succeededFuture(List.of());
  }
}
