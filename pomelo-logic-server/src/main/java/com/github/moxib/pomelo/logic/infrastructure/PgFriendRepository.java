package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;

/**
 * 基于 PostgreSQL 的好友关系读侧仓储实现。
 */
public class PgFriendRepository implements FriendRepository {

  private static final String LIST_FRIENDS_SQL = """
    SELECT u.id, u.user_name, u.nickname, u.avatar, u.signature, u.status, f.created_at AS friended_at
    FROM im_friend f
    JOIN im_user me ON f.user_id = me.id
    JOIN im_user u  ON f.friend_id = u.id
    WHERE me.id = $1 AND f.status = 1 ORDER BY f.created_at DESC
    """;

  private static final String LIST_PENDING_SQL = """
    SELECT u.id, u.user_name, u.nickname, u.avatar, u.signature, u.status, f.created_at AS requested_at
    FROM im_friend f
    JOIN im_user me ON f.friend_id = me.id
    JOIN im_user u  ON f.user_id = u.id
    WHERE me.id = $1 AND f.status = 0 ORDER BY f.created_at DESC
    """;

  private final Pool pool;

  public PgFriendRepository(Pool pool) {
    this.pool = pool;
  }

  @Override
  public Future<List<FriendSummary>> listAcceptedFriends(long userId) {
    return pool.preparedQuery(LIST_FRIENDS_SQL)
      .execute(Tuple.of(userId))
      .map(rows -> toSummaries(rows, "friended_at"));
  }

  @Override
  public Future<List<FriendSummary>> listPendingRequests(long userId) {
    return pool.preparedQuery(LIST_PENDING_SQL)
      .execute(Tuple.of(userId))
      .map(rows -> toSummaries(rows, "requested_at"));
  }

  private static List<FriendSummary> toSummaries(RowSet<Row> rows, String timeColumn) {
    List<FriendSummary> result = new ArrayList<>();
    for (Row r : rows) {
      result.add(new FriendSummary(
        r.getLong("id"),
        r.getString("user_name"),
        r.getString("nickname"),
        r.getString("avatar"),
        r.getString("signature"),
        r.getInteger("status"),
        r.getLong(timeColumn)
      ));
    }
    return result;
  }
}
