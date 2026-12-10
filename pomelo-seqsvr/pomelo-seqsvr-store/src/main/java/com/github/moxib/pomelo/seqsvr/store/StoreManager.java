package com.github.moxib.pomelo.seqsvr.store;

import com.github.moxib.pomelo.seqsvr.proto.RangeId;
import com.github.moxib.pomelo.seqsvr.proto.Router;
import com.github.moxib.pomelo.seqsvr.proto.SeqSvrConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;

/**
 * 基于 MappedByteBuffer 的持久化存储管理器。
 * mmap 文件 + 路由表 JSON 文件。
 * <p>
 * 文件格式：
 *   set_{idBegin}_{size}.db      — mmap 文件，每个 section 8 字节存储 max_seq
 *   router_{idBegin}_{size}.dat  — JSON 文件，存储路由表
 */
public class StoreManager {

  private static final Logger LOG = LoggerFactory.getLogger(StoreManager.class);

  private final Object writeLock = new Object();
  private final RangeId setId;
  private final MappedByteBuffer sectionMaxSeqsBuf;
  private final int sectionCount;
  private final RandomAccessFile sectionFile;
  private final Path routeTablePath;
  private volatile Router cacheRouter;
  private volatile int persistedRouterVersion;
  private boolean closed;

  /**
   * 创建 StoreManager，对应 Go 的 MustNewStoreManager。
   *
   * @param setId   Set ID 范围
   * @param dataDir mmap 和路由表文件存储目录
   */
  public StoreManager(RangeId setId, String dataDir) throws IOException {
    this.setId = setId;
    this.sectionCount = setId.calcSetSectionSize();
    // sectionCount * 8
    long sectionMemSize = (long) sectionCount << 3;

    // mmap 文件: set_{idBegin}_{size}.db
    String seqFileName = String.format("set_%d_%d.db", setId.getIdBegin(), setId.getSize());
    Path seqFilePath = Path.of(dataDir, seqFileName);
    boolean isFirst = !Files.exists(seqFilePath);

    sectionFile = new RandomAccessFile(seqFilePath.toFile(), "rw");
    if (isFirst) {
      sectionFile.setLength(sectionMemSize);
    } else {
      long existingSize = sectionFile.length();
      if (existingSize != sectionMemSize) {
        throw new IllegalStateException(
          String.format("section file size mismatch: expected %d, got %d", sectionMemSize, existingSize));
      }
    }

    sectionMaxSeqsBuf = sectionFile.getChannel().map(
      FileChannel.MapMode.READ_WRITE, 0, sectionMemSize);
    sectionMaxSeqsBuf.order(ByteOrder.LITTLE_ENDIAN);

    if (isFirst) {
      // 清零初始化
      for (int i = 0; i < sectionCount; i++) {
        sectionMaxSeqsBuf.putLong(i * 8, 0L);
      }
      // 首次创建必须 force，确保文件落盘
      sectionMaxSeqsBuf.force();
    }

    // 路由表文件: router_{idBegin}_{size}.dat
    String routeFileName = String.format("router_%d_%d.dat", setId.getIdBegin(), setId.getSize());
    this.routeTablePath = Path.of(dataDir, routeFileName);
    // 清理崩溃残留的临时文件
    Files.deleteIfExists(tempRouteTablePath());

    if (Files.exists(routeTablePath)) {
      String json = Files.readString(routeTablePath, StandardCharsets.UTF_8);
      if (!json.isBlank()) {
        this.cacheRouter = RouterJsonCodec.decode(json);
      }
    }

    if (this.cacheRouter == null) {
      this.cacheRouter = new Router(0, new ArrayList<>());
    }
    this.persistedRouterVersion = this.cacheRouter.getVersion();

    LOG.info("StoreManager initialized: set={}, sections={}, memSize={}bytes, routerVersion={}, dataDir={}",
      setId.getIdBegin(), sectionCount, sectionMemSize, persistedRouterVersion, dataDir);
  }

  // ==================== Section MaxSeq 读写 ====================

  /**
   * 设置 section max_seq
   * 只有当新值大于旧值时才更新，并且向上取整到 SEQ_STEP 边界。
   * 返回存储生效后的 max_seq（写入时为对齐值；未写入时返回旧值）。
   */
  public long setSectionMaxSeq(int id, long maxSeq) {
    RangeId.SectionResult result = setId.calcSectionID(id);
    if (!result.isFound()) {
      LOG.error("setSectionMaxSeq: id {} not in set {}", id, setId.getIdBegin());
      return 0;
    }

    int sectionIdx = result.getSectionIdx();
    synchronized (writeLock) {
      if (closed) {
        throw new IllegalStateException("StoreManager already closed");
      }
      long oldMaxSeq = sectionMaxSeqsBuf.getLong(sectionIdx * 8);

      if (maxSeq > oldMaxSeq) {
        // 向上取整到 SEQ_STEP 边界
        long newMaxSeq = ((maxSeq / SeqSvrConstants.SEQ_STEP) + 1) * SeqSvrConstants.SEQ_STEP;
        sectionMaxSeqsBuf.putLong(sectionIdx * 8, newMaxSeq);
        sectionMaxSeqsBuf.force();
        return newMaxSeq;
      }

      // 未写入：返回当前生效值，保证调用方（AllocSvr 回填）得到真实持久化值
      return oldMaxSeq;
    }
  }

  /**
   * 获取所有 section 的 max_seq 数组
   */
  public long[] getMaxSeqsData() {
    long[] maxSeqs = new long[sectionCount];
    for (int i = 0; i < sectionCount; i++) {
      maxSeqs[i] = sectionMaxSeqsBuf.getLong(i * 8);
    }
    return maxSeqs;
  }

  // ==================== 路由表读写 ====================

  /**
   * 获取缓存的路由表（返回防御性副本，防止调用方原地修改污染已持久化缓存）
   */
  public Router getCacheRouter() {
    return RouterJsonCodec.decode(RouterJsonCodec.encode(cacheRouter));
  }

  /**
   * 原子保存路由表到文件并更新缓存。
   * 拒绝低于当前已持久化版本的写入，防止乱序或仲裁重启归零覆盖高版本路由表；
   * 采用临时文件 + fsync + 原子 rename，避免写半截崩溃导致文件损坏。
   */
  public void saveCacheRouter(Router router) throws IOException {
    if (router == null) {
      throw new IllegalArgumentException("router must not be null");
    }
    synchronized (writeLock) {
      if (closed) {
        throw new IllegalStateException("StoreManager already closed");
      }
      if (router.getVersion() < persistedRouterVersion) {
        throw new IllegalArgumentException(String.format(
          "rejecting stale router version %d (current persisted version is %d)",
          router.getVersion(), persistedRouterVersion));
      }
      String json = RouterJsonCodec.encode(router);
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
      Path tmpPath = tempRouteTablePath();
      try (FileChannel channel = FileChannel.open(
          tmpPath,
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING)) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      try {
        Files.move(tmpPath, routeTablePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmpPath, routeTablePath, StandardCopyOption.REPLACE_EXISTING);
      }
      this.cacheRouter = RouterJsonCodec.decode(json);
      this.persistedRouterVersion = router.getVersion();
      LOG.info("Route table saved: version={}, nodes={}", router.getVersion(), router.getNodeList().size());
    }
  }

  private Path tempRouteTablePath() {
    return routeTablePath.resolveSibling(routeTablePath.getFileName() + ".tmp");
  }

  // ==================== 生命周期 ====================

  public void close() throws IOException {
    synchronized (writeLock) {
      if (closed) {
        return;
      }
      closed = true;
      sectionMaxSeqsBuf.force();
      if (sectionFile != null) {
        sectionFile.close();
      }
      LOG.info("StoreManager closed");
    }
  }

  public RangeId getSetId() { return setId; }
  public int getSectionCount() { return sectionCount; }
}
