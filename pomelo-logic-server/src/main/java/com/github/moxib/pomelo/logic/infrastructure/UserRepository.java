package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;

/**
 * 用户表（im_user）仓储接口。
 */
public interface UserRepository {

  /** 用户记录快照（供认证、资料查询与改密复用） */
  record UserRecord(
    long id,
    String userName,
    String nickname,
    String avatar,
    String signature,
    String email,
    String passwordHash,
    int status,
    long createdAt
  ) {}

  /** 幂等插入新用户；用户名冲突时返回 false */
  Future<Boolean> insertUser(
    long id,
    String userName,
    String nickname,
    String avatar,
    String email,
    String passwordHash,
    long now
  );

  Future<UserRecord> findById(long id);

  Future<UserRecord> findByUserName(String userName);

  Future<String> findPasswordHash(long id);

  Future<Void> updatePassword(long id, String passwordHash, long now);

  Future<Void> updateEmail(long id, String email, long now);
}
