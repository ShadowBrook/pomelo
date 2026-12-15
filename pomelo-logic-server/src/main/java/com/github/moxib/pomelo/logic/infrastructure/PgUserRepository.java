package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;

/**
 * 基于 PostgreSQL 的用户仓储实现。
 */
public class PgUserRepository implements UserRepository {

  private static final String INSERT_USER_SQL = """
    INSERT INTO im_user (id, user_name, nickname, avatar, email, password, status, created_at, updated_at)
    VALUES ($1, $2, $3, $4, $5, $6, 0, $7, $7) ON CONFLICT (user_name) DO NOTHING
    """;

  private static final String FIND_BY_ID_SQL = """
    SELECT id, user_name, nickname, avatar, signature, email, status, created_at
    FROM im_user WHERE id = $1
    """;

  private static final String FIND_BY_USERNAME_SQL = """
    SELECT id, user_name, nickname, avatar, signature, email, password, status, created_at
    FROM im_user WHERE user_name = $1
    """;

  private static final String FIND_PASSWORD_SQL = """
    SELECT password FROM im_user WHERE id = $1
    """;

  private static final String UPDATE_PASSWORD_SQL = """
    UPDATE im_user SET password = $1, updated_at = $2 WHERE id = $3
    """;

  private static final String UPDATE_EMAIL_SQL = """
    UPDATE im_user SET email = $1, updated_at = $2 WHERE id = $3
    """;

  private final Pool pool;

  public PgUserRepository(Pool pool) {
    this.pool = pool;
  }

  @Override
  public Future<Boolean> insertUser(
      long id,
      String userName,
      String nickname,
      String avatar,
      String email,
      String passwordHash,
      long now) {
    return pool.preparedQuery(INSERT_USER_SQL)
      .execute(Tuple.of(id, userName, nickname, avatar, email, passwordHash, now))
      .map(rows -> rows.rowCount() > 0);
  }

  @Override
  public Future<UserRecord> findById(long id) {
    return pool.preparedQuery(FIND_BY_ID_SQL)
      .execute(Tuple.of(id))
      .map(rows -> {
        if (rows.size() == 0) {
          return null;
        }
        return toRecord(rows.iterator().next(), false);
      });
  }

  @Override
  public Future<UserRecord> findByUserName(String userName) {
    return pool.preparedQuery(FIND_BY_USERNAME_SQL)
      .execute(Tuple.of(userName))
      .map(rows -> {
        if (rows.size() == 0) {
          return null;
        }
        return toRecord(rows.iterator().next(), true);
      });
  }

  @Override
  public Future<String> findPasswordHash(long id) {
    return pool.preparedQuery(FIND_PASSWORD_SQL)
      .execute(Tuple.of(id))
      .map(rows -> rows.size() == 0 ? null : rows.iterator().next().getString("password"));
  }

  @Override
  public Future<Void> updatePassword(long id, String passwordHash, long now) {
    return pool.preparedQuery(UPDATE_PASSWORD_SQL)
      .execute(Tuple.of(passwordHash, now, id))
      .map((Void) null);
  }

  @Override
  public Future<Void> updateEmail(long id, String email, long now) {
    return pool.preparedQuery(UPDATE_EMAIL_SQL)
      .execute(Tuple.of(email, now, id))
      .map((Void) null);
  }

  private static UserRecord toRecord(Row r, boolean includePassword) {
    return new UserRecord(
      r.getLong("id"),
      r.getString("user_name"),
      r.getString("nickname"),
      r.getString("avatar"),
      r.getString("signature"),
      r.getString("email"),
      includePassword ? r.getString("password") : null,
      r.getInteger("status"),
      r.getLong("created_at")
    );
  }
}
