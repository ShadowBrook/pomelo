package com.github.moxib.pomelo.logic.id;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SnowflakeIdGeneratorTest {

  private final SnowflakeIdGenerator generator = new SnowflakeIdGenerator(1);

  @Test
  @DisplayName("生成单个 ID")
  void testNextId() {
    long id = generator.nextId();
    assertTrue(id > 0, "ID 应大于 0");
    System.out.println("ID: " + id);
  }

  @Test
  @DisplayName("ID 严格递增")
  void testMonotonicIncreasing() {
    long prev = generator.nextId();
    for (int i = 0; i < 10000; i++) {
      long cur = generator.nextId();
      assertTrue(cur > prev, "ID 应严格递增: " + prev + " -> " + cur);
      prev = cur;
    }
  }

  @Test
  @DisplayName("多线程并发生成 ID 唯一性")
  void testConcurrencyUniqueness() throws Exception {
    SnowflakeIdGenerator gen = new SnowflakeIdGenerator(2);
    int threadCount = 10;
    int idsPerThread = 5000;
    Set<Long> allIds = new HashSet<>(threadCount * idsPerThread);
    CountDownLatch latch = new CountDownLatch(threadCount);
    AtomicInteger failures = new AtomicInteger(0);

    for (int t = 0; t < threadCount; t++) {
      new Thread(() -> {
        try {
          for (int i = 0; i < idsPerThread; i++) {
            long id = gen.nextId();
            synchronized (allIds) {
              if (!allIds.add(id)) {
                failures.incrementAndGet();
                System.err.println("重复 ID: " + id);
              }
            }
          }
        } finally {
          latch.countDown();
        }
      }, "snowflake-test-" + t).start();
    }

    assertTrue(latch.await(30, TimeUnit.SECONDS), "应在 30s 内完成");
    assertEquals(0, failures.get(), "不应有任何重复 ID");
    assertEquals(threadCount * idsPerThread, allIds.size(), "ID 数量应匹配");
  }

  @Test
  @DisplayName("提取时间戳")
  void testExtractTimestamp() {
    long before = System.currentTimeMillis();
    long id = generator.nextId();
    // 高吞吐同毫秒跨序列借位时逻辑时钟允许超前，单个新实例首次调用与物理时钟一致
    SnowflakeIdGenerator fresh = new SnowflakeIdGenerator(1);
    long freshBefore = System.currentTimeMillis();
    long freshId = fresh.nextId();
    long freshAfter = System.currentTimeMillis();

    assertTrue(id > 0 && before > 0);
    long extracted = SnowflakeIdGenerator.extractTimestamp(freshId);
    assertTrue(extracted >= freshBefore, "提取的时间戳不应早于生成前: " + extracted + " < " + freshBefore);
    assertTrue(extracted <= freshAfter, "提取的时间戳不应晚于生成后: " + extracted + " > " + freshAfter);
  }

  @Test
  @DisplayName("容忍阈值内的时钟回拨采用无阻塞逻辑时钟借位，严格单调且零睡眠")
  void testClockBackwardLogicalBorrowWithoutBlocking() {
    AtomicLong fakeClock = new AtomicLong(1_800_000_000_000L);
    SnowflakeIdGenerator gen = new SnowflakeIdGenerator(7, fakeClock::get);

    long first = gen.nextId();
    // 模拟时钟回拨 3000ms（在 5000ms 容忍上限内）
    fakeClock.addAndGet(-3000L);

    long startNs = System.nanoTime();
    long prev = first;
    // 连续生成 5000 个 ID（跨越 4096 序列上限，触发 +1ms 逻辑借位）
    for (int i = 0; i < 5000; i++) {
      long cur = gen.nextId();
      assertTrue(cur > prev, "回拨借位期间 ID 必须严格递增");
      prev = cur;
    }
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    assertTrue(elapsedMs < 500, "逻辑借位不得 sleep 阻塞线程，实际耗时=" + elapsedMs + "ms");

    // 时钟恢复追上后平滑切回物理时钟
    fakeClock.addAndGet(10_000L);
    long recovered = gen.nextId();
    assertTrue(recovered > prev, "时钟恢复后 ID 继续严格递增");
    assertEquals(fakeClock.get(), SnowflakeIdGenerator.extractTimestamp(recovered));
  }

  @Test
  @DisplayName("时钟回拨超过容忍上限时立即抛异常，不阻塞且不污染状态")
  void testClockBackwardBeyondThresholdFailsFast() {
    AtomicLong fakeClock = new AtomicLong(1_800_000_000_000L);
    SnowflakeIdGenerator gen = new SnowflakeIdGenerator(7, fakeClock::get);

    long first = gen.nextId();
    fakeClock.addAndGet(-(SnowflakeIdGenerator.MAX_BACKWARD_MS + 10));

    assertThrows(IllegalStateException.class, gen::nextId);
    assertEquals(1_800_000_000_000L, gen.lastTimestampForTest(), "异常拒绝不得回退内部时间戳");
    assertTrue(first > 0);
  }

  @Test
  @DisplayName("提取 worker ID")
  void testExtractWorkerId() {
    SnowflakeIdGenerator gen1 = new SnowflakeIdGenerator(42);
    long id = gen1.nextId();
    assertEquals(42, SnowflakeIdGenerator.extractWorkerId(id));

    SnowflakeIdGenerator gen2 = new SnowflakeIdGenerator(1023);
    id = gen2.nextId();
    assertEquals(1023, SnowflakeIdGenerator.extractWorkerId(id));
  }

  @Test
  @DisplayName("非法 worker ID 应抛异常")
  void testInvalidWorkerId() {
    assertThrows(IllegalArgumentException.class, () -> new SnowflakeIdGenerator(-1));
    assertThrows(IllegalArgumentException.class, () -> new SnowflakeIdGenerator(1024));
  }

  @Test
  @DisplayName("worker ID 边界值")
  void testWorkerIdBoundaries() {
    assertDoesNotThrow(() -> {
      new SnowflakeIdGenerator(0).nextId();
      new SnowflakeIdGenerator(1023).nextId();
    });
  }
}
