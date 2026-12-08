package com.github.moxib.pomelo.seqsvr.alloc;

import com.github.moxib.pomelo.seqsvr.proto.AllocState;
import com.github.moxib.pomelo.seqsvr.proto.RangeId;
import com.github.moxib.pomelo.seqsvr.proto.Router;
import com.github.moxib.pomelo.seqsvr.proto.RouterNode;
import com.github.moxib.pomelo.seqsvr.proto.SeqSvrConstants;
import com.github.moxib.pomelo.seqsvr.rpc.StoreAccessor;
import com.github.moxib.pomelo.seqsvr.store.LocalStoreAccessor;
import com.github.moxib.pomelo.seqsvr.store.StoreManager;
import io.vertx.core.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 租约机制与状态机测试：
 * <ul>
 *   <li>租约失效 → ERROR 停止发号，恢复后回到 INITED</li>
 *   <li>号段被收回 → 立即卸载（停止服务）</li>
 *   <li>新增号段 → pending 延迟生效（旧 AllocSvr 停止后才服务）</li>
 *   <li>saveMaxSeq 以 Store 对齐返回值回填</li>
 * </ul>
 */
@DisplayName("AllocManager 租约与状态机测试")
class AllocManagerLeaseTest {

  private static final int SECTION = SeqSvrConstants.SECTION_SIZE;

  private Path tempDir;
  private StoreManager storeManager;
  private FlakyStoreAccessor store;
  private AllocManager alloc;

  @BeforeEach
  void setUp() throws Exception {
    tempDir = Files.createTempDirectory("seqsvr-test-lease-");
    RangeId setId = new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE);
    storeManager = new StoreManager(setId, tempDir.toString());
    store = new FlakyStoreAccessor(new LocalStoreAccessor(storeManager));
    alloc = newAlloc(new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE));
  }

  @AfterEach
  void tearDown() throws IOException {
    if (storeManager != null) {
      storeManager.close();
    }
    if (tempDir != null) {
      try (var files = Files.walk(tempDir)) {
        files.sorted(Comparator.reverseOrder()).forEach(p -> {
          try { Files.deleteIfExists(p); } catch (IOException ignored) {}
        });
      }
    }
  }

  private AllocManager newAlloc(RangeId nodeRange) throws Exception {
    return newAlloc(nodeRange, AllocManager.LEASE_TIMEOUT_MS, AllocManager.SYNC_LEASE_TIMEOUT_MS);
  }

  private AllocManager newAlloc(RangeId nodeRange, long leaseTimeoutMs, long syncLeaseMs) throws Exception {
    RouterNode myNode = new RouterNode("node-1", "127.0.0.1", 0, Collections.singletonList(nodeRange));
    AllocManager m = new AllocManager(store, new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE), myNode,
      SeqSvrConstants.DEBUG_MAX_ID_SIZE, leaseTimeoutMs, false, syncLeaseMs);
    await(m.init());
    return m;
  }

  private static void await(Future<Void> future) throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    future.onComplete(ar -> {
      if (ar.failed()) err.set(ar.cause());
      latch.countDown();
    });
    if (!latch.await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("future timed out");
    }
    if (err.get() != null) {
      throw new AssertionError("future failed", err.get());
    }
  }

  @Test
  @DisplayName("租约失效：心跳超时后状态置 ERROR，拒绝发号")
  void testLeaseExpiryStopsServing() {
    assertDoesNotThrow(() -> alloc.fetchNextSequence(999999, 0), "正常时应可发号");

    long now = System.currentTimeMillis();
    alloc.backdateLeaseForTest(now - AllocManager.LEASE_TIMEOUT_MS - 1000);
    alloc.checkLease(now);

    assertEquals(AllocState.ERROR, alloc.getState(), "租约失效后应为 ERROR");
    assertThrows(IllegalStateException.class, () -> alloc.fetchNextSequence(1, 0), "ERROR 状态应拒绝发号");
  }

  @Test
  @DisplayName("租约恢复：重新读到 StoreSvr 后重载 max_seq 回到 INITED")
  void testLeaseRecovers() throws Exception {
    long now = System.currentTimeMillis();
    alloc.backdateLeaseForTest(now - AllocManager.LEASE_TIMEOUT_MS - 1000);
    alloc.checkLease(now);
    assertEquals(AllocState.ERROR, alloc.getState());

    // 模拟 StoreSvr 恢复：syncLease 成功刷新心跳
    await(alloc.syncLease());
    alloc.checkLease(System.currentTimeMillis());
    assertEquals(AllocState.INITED, alloc.getState(), "租约恢复后应回到 INITED");

    long first = alloc.fetchNextSequence(1, 0).getSeq();
    assertTrue(first > 0, "恢复后应能发号");
  }

  @Test
  @DisplayName("StoreSvr 写入失败时发号仍继续，但恢复后不回退")
  void testWriteFailureThenRecovery() throws Exception {
    store.setFailWrites(true);
    long seq = alloc.fetchNextSequence(7, 0).getSeq();
    assertTrue(seq > 0, "写失败不应阻塞发号");

    store.setFailWrites(false);
    // 继续分配，跨批次提升后 Store 值应 >= 内存值
    for (int i = 0; i < SeqSvrConstants.SEQ_STEP + 10; i++) {
      alloc.fetchNextSequence(7, 0);
    }
    long storeMax = storeManager.getMaxSeqsData()[0];
    long memMax = alloc.getSectionMaxSeq(0);
    assertTrue(memMax >= storeMax, "内存 section max 不应低于 Store 持久化值: mem=" + memMax + ", store=" + storeMax);
  }

  @Test
  @DisplayName("号段被收回：立即卸载，停止服务该号段")
  void testSectionUnloadedImmediately() {
    // 缩小 node-1 到只覆盖 section 0
    RouterNode narrow = new RouterNode("node-1", "127.0.0.1", 0,
      Collections.singletonList(new RangeId(0, SECTION)));
    alloc.updateRouter(new Router(1, Collections.singletonList(narrow)));

    // section 0 仍可服务
    assertDoesNotThrow(() -> alloc.fetchNextSequence(5, 0));
    // section 1 已被卸载
    assertThrows(IllegalArgumentException.class, () -> alloc.fetchNextSequence(SECTION, 0));
    assertFalse(alloc.getActiveSections().contains(1), "section 1 应已从 active 移除");
  }

  @Test
  @DisplayName("新增号段：pending 延迟生效，旧节点停止后才服务")
  void testNewSectionPendingDelay() throws Exception {
    // 初始只覆盖 section 0
    AllocManager narrow = newAlloc(new RangeId(0, SECTION));

    // 路由表扩到覆盖 section 0 + 1
    RouterNode wide = new RouterNode("node-1", "127.0.0.1", 0,
      Collections.singletonList(new RangeId(0, 2 * SECTION)));
    long now = System.currentTimeMillis();
    narrow.updateRouter(new Router(2, Collections.singletonList(wide)));

    // section 1 处于 pending，未生效
    assertTrue(narrow.getPendingSections().containsKey(1), "section 1 应为 pending");
    assertFalse(narrow.getActiveSections().contains(1), "section 1 尚未激活");
    assertThrows(IllegalArgumentException.class, () -> narrow.fetchNextSequence(SECTION, 0),
      "pending 中不应服务该号段");

    // 超过 pending 激活延迟后激活。生产环境 4s sync 会持续刷新租约心跳，这里同步推进心跳，避免误触租约超时
    long activationTime = now + narrow.getPendingActivateDelayMs() + 1;
    narrow.backdateLeaseForTest(activationTime);
    narrow.checkLease(activationTime);
    assertFalse(narrow.getPendingSections().containsKey(1), "激活后不再 pending");
    assertTrue(narrow.getActiveSections().contains(1), "激活后应服务");
    long first = narrow.fetchNextSequence(SECTION, 0).getSeq();
    assertTrue(first > 0, "section 1 首个 seq 应为正数");
  }

  @Test
  @DisplayName("saveMaxSeq 以 Store 对齐返回值回填内存 section max")
  void testSaveMaxSeqAlignedBackfill() {
    // 首次分配触发批次提升：Store 对齐到 10000
    alloc.fetchNextSequence(100, 0);
    assertEquals(10000L, alloc.getSectionMaxSeq(0), "内存 section max 应为 Store 对齐值");
    assertEquals(10000L, storeManager.getMaxSeqsData()[0], "Store 持久化应为对齐值");
  }

  @Test
  @DisplayName("租约常量：停服阈值 15s，pending 激活延迟必须严格大于停服阈值")
  void testLeaseConstantsKeepMigrationInvariant() throws Exception {
    AllocManager m = newAlloc(new RangeId(0, SECTION));
    assertEquals(15000, AllocManager.LEASE_TIMEOUT_MS, "停服阈值应放宽到 15s");
    assertEquals(AllocManager.LEASE_TIMEOUT_MS + AllocManager.SYNC_LEASE_TIMEOUT_MS,
      m.getPendingActivateDelayMs(), "pending 激活延迟 = 停服阈值 + 一个同步周期");
    assertTrue(m.getPendingActivateDelayMs() > AllocManager.LEASE_TIMEOUT_MS,
      "不变量：新号段必须等旧 owner 停服上界过去后才能服务，否则迁移期双写同一 section");
  }

  @Test
  @DisplayName("6s 无成功 store 读仍服务，超过 15s 阈值才停服")
  void testLeaseThresholdDecoupledFromPendingActivation() {
    assertDoesNotThrow(() -> alloc.fetchNextSequence(3, 0), "正常时应可发号");

    long now = System.currentTimeMillis();
    // 6s 读停顿：旧实现（5s 阈值）已停服，新实现应仍在服务
    alloc.backdateLeaseForTest(now - 6000);
    alloc.checkLease(now);
    assertEquals(AllocState.INITED, alloc.getState(), "6s 读停顿不应触发停服（阈值 15s）");
    assertDoesNotThrow(() -> alloc.fetchNextSequence(4, 0), "6s 读停顿内应可继续发号");

    // 超过 15s 阈值：停服
    alloc.backdateLeaseForTest(now - AllocManager.LEASE_TIMEOUT_MS - 1000);
    alloc.checkLease(now);
    assertEquals(AllocState.ERROR, alloc.getState(), "超过 15s 阈值应停服");
    assertThrows(IllegalStateException.class, () -> alloc.fetchNextSequence(5, 0));
  }

  @Test
  @DisplayName("pending 激活延迟随停服阈值放大（放宽停服阈值不得缩短迁移保护窗口）")
  void testPendingActivationDelayScalesWithLeaseThreshold() throws Exception {
    AllocManager shortLease = newAlloc(new RangeId(0, SECTION), 1000, 200);
    AllocManager longLease = newAlloc(new RangeId(0, SECTION), 20000, 200);

    assertEquals(1200, shortLease.getPendingActivateDelayMs(), "短租约下 = 1000 + 200");
    assertEquals(20200, longLease.getPendingActivateDelayMs(), "长租约下 = 20000 + 200");
    assertTrue(shortLease.getPendingActivateDelayMs() > 1000, "短租约也必须大于停服阈值");
    assertTrue(longLease.getPendingActivateDelayMs() > 20000,
      "停服阈值放宽到 20s 时保护窗口必须同步放大到 20s 以上");
  }

  @Test
  @DisplayName("pending 号段在激活延迟内不服务，到期才激活（迁移保护窗口）")
  void testPendingActivationBoundary() throws Exception {
    AllocManager m = newAlloc(new RangeId(0, SECTION), 1000, 200);
    RouterNode wide = new RouterNode("node-1", "127.0.0.1", 0,
      Collections.singletonList(new RangeId(0, 2 * SECTION)));
    long now = System.currentTimeMillis();
    m.updateRouter(new Router(2, Collections.singletonList(wide)));
    assertTrue(m.getPendingSections().containsKey(1), "扩容后 section 1 应为 pending");

    // 差 1ms 到期：仍不得服务（此时旧 owner 可能还没停服）
    long beforeDue = now + m.getPendingActivateDelayMs() - 1;
    m.backdateLeaseForTest(beforeDue);
    m.checkLease(beforeDue);
    assertTrue(m.getPendingSections().containsKey(1), "未到激活延迟不应激活");
    assertThrows(IllegalArgumentException.class, () -> m.fetchNextSequence(SECTION, 0),
      "pending 中不应服务该号段");

    // 到期：激活并开始服务
    long due = now + m.getPendingActivateDelayMs();
    m.backdateLeaseForTest(due);
    m.checkLease(due);
    assertFalse(m.getPendingSections().containsKey(1), "到期后不应再 pending");
    assertTrue(m.getActiveSections().contains(1), "到期后应服务新号段");
    assertTrue(m.fetchNextSequence(SECTION, 0).getSeq() > 0, "激活后应能发号");
  }

  // ==================== 号段划回与租约恢复不得绕过保护窗口 ====================

  /** Mediate 模式节点（等待分配，不自举），短租约让保护窗口只有 1.2s */
  private AllocManager waitingAlloc(String nodeId) throws Exception {
    RouterNode myNode = new RouterNode(nodeId, "127.0.0.1", 0, List.of());
    AllocManager m = new AllocManager(store, new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE), myNode,
      SeqSvrConstants.DEBUG_MAX_ID_SIZE, 1000, true, 200);
    await(m.init());
    return m;
  }

  private static RouterNode owner(String nodeId, RangeId range) {
    return new RouterNode(nodeId, "127.0.0.1", 0, Collections.singletonList(range));
  }

  private void expireLease(AllocManager m) throws Exception {
    long now = System.currentTimeMillis();
    m.backdateLeaseForTest(now - AllocManager.LEASE_TIMEOUT_MS - 1000);
    m.checkLease(now);
    assertEquals(AllocState.ERROR, m.getState(), "前置条件：租约已失效");
    await(m.syncLease());
    m.checkLease(System.currentTimeMillis());
  }

  @Test
  @DisplayName("进程启动后首次获得路由：直接激活，无需等待（本进程此前没有发过号）")
  void testFirstAssignmentActivatesImmediately() throws Exception {
    AllocManager fresh = waitingAlloc("node-1");
    fresh.updateRouter(new Router(1, Collections.singletonList(
      owner("node-1", new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE)))));

    assertEquals(AllocState.INITED, fresh.getState());
    assertTrue(fresh.getPendingSections().isEmpty(), "首次分配不应有 pending");
    assertTrue(fresh.fetchNextSequence(5, 0).getSeq() > 0, "首次分配应立即可发号");
  }

  @Test
  @DisplayName("被移出路由后重新分回：号段必须重新经过 pending 保护窗口")
  void testReassignedSectionsWaitForPendingWindow() {
    RangeId whole = new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE);
    alloc.updateRouter(new Router(1, Collections.singletonList(owner("node-2", whole))));
    assertEquals(AllocState.WAIT_ROUTE_TABLE, alloc.getState());
    assertThrows(IllegalStateException.class, () -> alloc.fetchNextSequence(5, 0), "被移出后不得发号");

    long reassignedAt = System.currentTimeMillis();
    alloc.updateRouter(new Router(2, Collections.singletonList(owner("node-1", whole))));

    assertThrows(IllegalArgumentException.class, () -> alloc.fetchNextSequence(5, 0),
      "划回的号段仍在保护窗口内：原接手节点可能还没停服，此时发号会与其重复");
    assertTrue(alloc.getPendingSections().containsKey(0), "划回的号段应处于 pending");

    long due = reassignedAt + alloc.getPendingActivateDelayMs();
    alloc.backdateLeaseForTest(due);
    alloc.checkLease(due);
    assertTrue(alloc.getActiveSections().contains(0), "保护窗口过后应恢复服务");
    assertTrue(alloc.fetchNextSequence(5, 0).getSeq() > 0);
  }

  @Test
  @DisplayName("双节点：号段 A→B→A 划回后，A 在保护窗口内不发号，窗口过后不重发已发出的序号")
  void testHandbackToPreviousOwnerRespectsProtectionWindow() throws Exception {
    RangeId s0 = new RangeId(0, SECTION);
    RangeId s1 = new RangeId(SECTION, SECTION);
    AllocManager a = waitingAlloc("node-A");
    AllocManager b = waitingAlloc("node-B");
    Router split = new Router(1, List.of(owner("node-A", s0), owner("node-B", s1)));
    a.updateRouter(split);
    b.updateRouter(split);
    long issuedByA = a.fetchNextSequence(5, 0).getSeq();

    // A 与 Store 失联（不再同步路由），调度把 section 0 划给 B，随后又划回 A
    Router allToB = new Router(2, Collections.singletonList(owner("node-B", new RangeId(0, 2 * SECTION))));
    b.updateRouter(allToB);
    a.updateRouter(allToB);
    assertTrue(a.getActiveSections().isEmpty(), "A 已读到被移出的路由表，停止发号");
    long handedBackAt = System.currentTimeMillis();
    a.updateRouter(new Router(3, List.of(owner("node-A", s0), owner("node-B", s1))));

    assertThrows(IllegalArgumentException.class, () -> a.fetchNextSequence(5, 0),
      "A 刚拿回 section 0：B 可能仍在服务它，A 必须等待保护窗口");

    long due = handedBackAt + a.getPendingActivateDelayMs();
    a.backdateLeaseForTest(due);
    a.checkLease(due);
    assertTrue(a.fetchNextSequence(5, 0).getSeq() > issuedByA, "窗口过后恢复发号，且不得重发此前的序号");
  }

  @Test
  @DisplayName("租约恢复：待激活号段保留原标记时刻，不因失联重置或提前激活")
  void testLeaseRecoveryKeepsPendingWindow() throws Exception {
    AllocManager narrow = newAlloc(new RangeId(0, SECTION));
    narrow.updateRouter(new Router(2, Collections.singletonList(owner("node-1", new RangeId(0, 2 * SECTION)))));
    long markedAt = narrow.getPendingSections().get(1);
    assertFalse(narrow.getActiveSections().contains(1));

    expireLease(narrow);

    assertEquals(AllocState.INITED, narrow.getState(), "恢复后应回到可服务状态");
    assertEquals(markedAt, narrow.getPendingSections().get(1), "pending 标记时刻不得被重置");
    assertFalse(narrow.getActiveSections().contains(1), "失联期间不能把 pending 号段直接激活");
    assertThrows(IllegalArgumentException.class, () -> narrow.fetchNextSequence(SECTION, 0),
      "保护窗口尚未走完，恢复后仍不得服务该号段");
    assertTrue(narrow.fetchNextSequence(3, 0).getSeq() > 0, "原有号段恢复后应继续服务");
  }

  @Test
  @DisplayName("被移出路由的节点：租约恢复不得重新激活旧号段")
  void testLeaseRecoveryDoesNotReviveRemovedNode() throws Exception {
    RangeId whole = new RangeId(0, SeqSvrConstants.DEBUG_MAX_ID_SIZE);
    alloc.updateRouter(new Router(1, Collections.singletonList(owner("node-2", whole))));
    assertTrue(alloc.getActiveSections().isEmpty());

    expireLease(alloc);

    assertTrue(alloc.getActiveSections().isEmpty(), "节点已不在路由表中，恢复后不得服务任何号段");
    assertThrows(IllegalArgumentException.class, () -> alloc.fetchNextSequence(5, 0));
  }

  @Test
  @DisplayName("等待首次分配期间租约失联：恢复后不得激活节点声明的号段")
  void testLeaseRecoveryDoesNotActivateUnassignedSections() throws Exception {
    AllocManager unassigned = waitingAlloc("node-1");
    assertEquals(AllocState.WAIT_ROUTE_TABLE, unassigned.getState());

    expireLease(unassigned);

    assertEquals(AllocState.WAIT_ROUTE_TABLE, unassigned.getState(), "尚未获得路由，恢复后应继续等待分配");
    assertTrue(unassigned.getActiveSections().isEmpty(), "未分配的号段不得因租约恢复被激活");
    assertThrows(IllegalStateException.class, () -> unassigned.fetchNextSequence(5, 0), "仍在等待分配，不得发号");
  }
}
