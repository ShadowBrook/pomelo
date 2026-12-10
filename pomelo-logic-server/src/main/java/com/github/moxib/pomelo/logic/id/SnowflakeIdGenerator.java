package com.github.moxib.pomelo.logic.id;

import com.github.moxib.pomelo.metrics.PomeloMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Snowflake ID 生成器（64-bit 分布式唯一 ID）。
 *
 * <pre>
 * ┌─┬──────────────────────────┬─────────────┬──────────────────────┐
 * │0│     timestamp (41b)       │ worker (10b)│    sequence (12b)     │
 * │ │  ms since 2024-01-01     │  0 ~ 1023   │     0 ~ 4095         │
 * └─┴──────────────────────────┴─────────────┴──────────────────────┘
 * </pre>
 *
 * <ul>
 *   <li>Epoch: {@code 2024-01-01T00:00:00Z}（1704067200000），可用到 2093 年</li>
 *   <li>Worker ID: 由 {@link WorkerIdResolver} 解析（环境变量优先，Redis 租约兜底）</li>
 *   <li>时钟回拨 ≤ 5s：采用逻辑时钟借位（无睡眠、无自旋，绝不阻塞 Vert.x EventLoop）；> 5s：抛出 IllegalStateException</li>
 *   <li>线程安全，无外部 I/O 依赖</li>
 * </ul>
 *
 * <p>用于用户与消息主键：去中心化唯一，不依赖 Redis；消息序号由 seqsvr 分配。</p>
 */
public class SnowflakeIdGenerator {

  private static final Logger LOG = LoggerFactory.getLogger(SnowflakeIdGenerator.class);

  /** 起始时间戳（2024-01-01T00:00:00Z） */
  public static final long EPOCH = 1704067200000L;

  /** worker ID 占用位数 */
  private static final int WORKER_ID_BITS = 10;

  /** 序列号占用位数 */
  private static final int SEQUENCE_BITS = 12;

  /** worker ID 最大值 (1023) */
  private static final int MAX_WORKER_ID = (1 << WORKER_ID_BITS) - 1;

  /** 序列号掩码 (4095) */
  private static final int SEQUENCE_MASK = (1 << SEQUENCE_BITS) - 1;

  /** 时间戳左移位数 */
  private static final int TIMESTAMP_SHIFT = WORKER_ID_BITS + SEQUENCE_BITS;

  /** worker ID 左移位数 */
  private static final int WORKER_ID_SHIFT = SEQUENCE_BITS;

  /** 时钟回拨与逻辑时钟超前容忍上限（毫秒） */
  static final long MAX_BACKWARD_MS = 5000L;

  private final int workerId;

  private final LongSupplier clock;

  private final AtomicLong lastTimestamp;

  private final AtomicLong sequence;

  /**
   * @param workerId worker ID（0–1023）
   * @throws IllegalArgumentException 如果 workerId 不在范围内
   */
  public SnowflakeIdGenerator(int workerId) {
    this(workerId, System::currentTimeMillis);
  }

  SnowflakeIdGenerator(int workerId, LongSupplier clock) {
    if (workerId < 0 || workerId > MAX_WORKER_ID) {
      throw new IllegalArgumentException("workerId 必须在 0–" + MAX_WORKER_ID + " 之间，当前: " + workerId);
    }
    this.workerId = workerId;
    this.clock = clock;
    this.lastTimestamp = new AtomicLong(-1L);
    this.sequence = new AtomicLong(0);
  }

  /**
   * 生成下一个 ID。线程安全，本地无阻塞计算（不 sleep、不忙等自旋）。
   *
   * @return 全局唯一的 64-bit Snowflake ID
   * @throws IllegalStateException 时钟回拨或逻辑时钟超前超过 5 秒
   */
  public synchronized long nextId() {
    long now = currentTimeMillis();
    long lastTs = lastTimestamp.get();

    if (now < lastTs) {
      long backward = lastTs - now;
      if (backward > MAX_BACKWARD_MS) {
        throw new IllegalStateException(
          String.format("时钟回拨超过 %dms：上次 %d，当前 %d，差值 %dms",
            MAX_BACKWARD_MS, lastTs, now, backward));
      }
      PomeloMetrics.counter("im.snowflake.clock.backward.total").increment();
      LOG.debug("时钟回拨 {}ms，启用逻辑时钟借位: now={} lastTs={}", backward, now, lastTs);
    }

    long timestamp;
    long seq;
    if (now > lastTs) {
      // 物理时钟已推进到新毫秒，序列重置为 0
      timestamp = now;
      seq = 0L;
    } else {
      // 同毫秒并发或容忍窗口内的时钟回拨：沿用逻辑时间戳递增序列
      long nextSeq = (sequence.get() + 1) & SEQUENCE_MASK;
      if (nextSeq != 0L) {
        timestamp = lastTs;
        seq = nextSeq;
      } else {
        // 当前逻辑毫秒的 4096 个槽位耗尽，向下一逻辑毫秒借位 1ms，避免自旋阻塞 EventLoop
        long borrowedTs = lastTs + 1;
        long refreshedNow = currentTimeMillis();
        long drift = borrowedTs - refreshedNow;
        if (drift > MAX_BACKWARD_MS) {
          throw new IllegalStateException(
            String.format("逻辑时钟超前超过 %dms：逻辑 %d，当前 %d，差值 %dms",
              MAX_BACKWARD_MS, borrowedTs, refreshedNow, drift));
        }
        timestamp = Math.max(borrowedTs, refreshedNow);
        seq = 0L;
      }
    }

    lastTimestamp.set(timestamp);
    sequence.set(seq);

    return ((timestamp - EPOCH) << TIMESTAMP_SHIFT)
         | ((long) workerId << WORKER_ID_SHIFT)
         | seq;
  }

  /**
   * 从 ID 中提取时间戳（epoch 偏移量）。
   */
  public static long extractTimestamp(long id) {
    return (id >> TIMESTAMP_SHIFT) + EPOCH;
  }

  /**
   * 从 ID 中提取 worker ID。
   */
  public static int extractWorkerId(long id) {
    return (int) ((id >> WORKER_ID_SHIFT) & MAX_WORKER_ID);
  }

  private long currentTimeMillis() {
    return clock.getAsLong();
  }

  // ---- 供测试使用 ----

  long lastTimestampForTest() {
    return lastTimestamp.get();
  }

  long sequenceForTest() {
    return sequence.get();
  }
}
