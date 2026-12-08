package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.RedisOptions;
import io.vertx.redis.client.Request;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 单流锁的归属（真实 Redis + 真实 Lua）：释放必须比对令牌。
 * <p>
 * 无条件 DEL 的后果：新请求没抢到锁、走"繁忙提示"时把正在生成的那条流的锁删掉，
 * 该用户下一条提问立刻与上一条并行生成，分片互相穿插。
 */
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(VertxExtension.class)
@DisplayName("AI 单流锁归属")
class RedisAiStateStoreTest {

  private static final long USER_ID = 100L;
  private static final long AWAIT_MS = 5000;

  @Container
  static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
    .withExposedPorts(6379)
    .withReuse(true);

  private static RedisConnection connect(Vertx vertx) throws Exception {
    String uri = String.format("redis://%s:%d", redis.getHost(), redis.getMappedPort(6379));
    Redis client = Redis.createClient(vertx, new RedisOptions().setConnectionString(uri));
    return client.connect().toCompletionStage().toCompletableFuture().get(AWAIT_MS, TimeUnit.MILLISECONDS);
  }

  private static <T> T await(Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(AWAIT_MS, TimeUnit.MILLISECONDS);
  }

  @Test
  @DisplayName("同一用户第二次抢锁失败；用别人的令牌释放不会删掉持有者的锁")
  void wrongTokenDoesNotRelease(Vertx vertx) throws Exception {
    RedisConnection conn = connect(vertx);
    try {
      RedisAiStateStore store = new RedisAiStateStore(() -> conn);

      String token = await(store.tryAcquireStreamSlot(USER_ID, 60_000));
      assertNotNull(token);
      assertNull(await(store.tryAcquireStreamSlot(USER_ID, 60_000)), "已被占用时不能再抢到");

      await(store.releaseStreamSlot(USER_ID, "不是持有者的令牌"));
      assertNull(await(store.tryAcquireStreamSlot(USER_ID, 60_000)), "令牌不匹配时锁必须原样保留");

      await(store.releaseStreamSlot(USER_ID, token));
      assertNotNull(await(store.tryAcquireStreamSlot(USER_ID, 60_000)), "持有者释放后可以再次抢到");
    } finally {
      conn.close();
    }
  }

  @Test
  @DisplayName("锁过期后被新流接管：旧流收尾时的释放不能删掉新流的锁")
  void staleTokenCannotDeleteNewHolder(Vertx vertx) throws Exception {
    RedisConnection conn = connect(vertx);
    try {
      RedisAiStateStore store = new RedisAiStateStore(() -> conn);

      String stale = await(store.tryAcquireStreamSlot(USER_ID, 200));
      Thread.sleep(600);
      String current = await(store.tryAcquireStreamSlot(USER_ID, 60_000));
      assertNotNull(current, "旧锁过期后可以被重新抢占");

      await(store.releaseStreamSlot(USER_ID, stale));
      assertNull(await(store.tryAcquireStreamSlot(USER_ID, 60_000)), "新持有者的锁不受旧流收尾影响");
      await(conn.send(Request.cmd(Command.DEL).arg("ai:inflight:" + USER_ID)));
    } finally {
      conn.close();
    }
  }
}
