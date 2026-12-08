package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 单聊历史分页 SQL：过滤条件必须与排序使用同一组决胜键。
 * 只按 created_at 过滤时，与游标同毫秒、id 更小的消息会被严格小于排除，翻页永久跳过。
 */
class PgMessageRepositoryHistoryCursorTest {

  @Test
  void conversationHistoryFiltersOnTimeAndIdTiebreaker() {
    RecordingPool pool = new RecordingPool();
    PgMessageRepository repo = new PgMessageRepository(pool.proxy());

    repo.pullConversation("10:20", 1700000000123L, 9007199254740993L, 20);

    assertEquals(1, pool.sqls.size());
    String sql = pool.sqls.get(0);
    assertTrue(sql.contains("created_at < $2"), sql);
    assertTrue(sql.contains("created_at = $2 AND id < $3"),
      "同毫秒内必须用 id 决胜继续回退，否则这部分消息在翻页时被跳过: " + sql);
    assertTrue(sql.contains("ORDER BY created_at DESC, id DESC"), "排序与过滤须使用同一组键: " + sql);
    assertEquals("10:20", pool.params.get(0).getString(0));
    assertEquals(1700000000123L, pool.params.get(0).getLong(1));
    assertEquals(9007199254740993L, pool.params.get(0).getLong(2), "id 游标须按 long 原值下发（超出 JS 安全整数范围）");
    assertEquals(20, pool.params.get(0).getInteger(3));
  }

  @Test
  void firstPageUsesMaxTimeAndZeroId() {
    RecordingPool pool = new RecordingPool();
    PgMessageRepository repo = new PgMessageRepository(pool.proxy());

    repo.pullConversation("10:20", 0, 0, 50);

    assertEquals(Long.MAX_VALUE, pool.params.get(0).getLong(1), "首页时间游标取上界");
    assertEquals(0L, pool.params.get(0).getLong(2), "id 游标为 0，等值分支恒不成立");
    assertEquals(50, pool.params.get(0).getInteger(3));
  }

  private static final class RecordingPool {

    final List<String> sqls = new ArrayList<>();
    final List<Tuple> params = new ArrayList<>();

    Pool proxy() {
      return (Pool) Proxy.newProxyInstance(Pool.class.getClassLoader(), new Class<?>[]{Pool.class},
        (proxy, method, args) -> {
          if ("preparedQuery".equals(method.getName())) {
            return preparedQuery((String) args[0]);
          }
          if ("close".equals(method.getName())) {
            return Future.succeededFuture();
          }
          throw new UnsupportedOperationException("未预期的 Pool 调用: " + method.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private PreparedQuery<RowSet<Row>> preparedQuery(String sql) {
      return (PreparedQuery<RowSet<Row>>) Proxy.newProxyInstance(PreparedQuery.class.getClassLoader(),
        new Class<?>[]{PreparedQuery.class}, (proxy, method, args) -> {
          if ("execute".equals(method.getName())) {
            sqls.add(sql);
            params.add((Tuple) args[0]);
            return Future.succeededFuture(rowSet());
          }
          throw new UnsupportedOperationException("未预期的 PreparedQuery 调用: " + method.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private RowSet<Row> rowSet() {
      return (RowSet<Row>) Proxy.newProxyInstance(RowSet.class.getClassLoader(),
        new Class<?>[]{RowSet.class}, (proxy, method, args) -> switch (method.getName()) {
          case "size" -> 0;
          case "iterator" -> Collections.<Row>emptyList().iterator();
          default -> throw new UnsupportedOperationException("未预期的 RowSet 调用: " + method.getName());
        });
    }
  }
}
