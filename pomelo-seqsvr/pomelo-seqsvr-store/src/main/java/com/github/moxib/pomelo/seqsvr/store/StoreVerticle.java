package com.github.moxib.pomelo.seqsvr.store;

import com.github.moxib.pomelo.seqsvr.proto.RangeId;
import com.github.moxib.pomelo.seqsvr.proto.Router;
import com.github.moxib.pomelo.seqsvr.rpc.SeqSvrAddresses;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.VerticleBase;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * StoreSvr Verticle — 持久化存储层。
 * <p>
 * 通过 EventBus 暴露四个 RPC（对应 Go StoreManager）：
 * <ul>
 *   <li>{@code seqsvr.store.loadMaxSeqsData} — 返回本 Set 全部 section 的 max_seq</li>
 *   <li>{@code seqsvr.store.saveMaxSeq} — 持久化 section max_seq，返回对齐后的新值</li>
 *   <li>{@code seqsvr.store.loadRouteTable} — 返回路由表</li>
 *   <li>{@code seqsvr.store.saveRouteTable} — 保存路由表</li>
 * </ul>
 * <p>
 * 除共享地址外，还按 replicaId 注册副本专属地址（{@code seqsvr.store.<replicaId>.*}），
 * 供 NRW 多副本客户端逐副本读写（Phase 5）。
 * 磁盘刷盘（force/fsync）统一交由单线程有序 WorkerExecutor 执行，避免 I/O 抖动阻塞 EventLoop 影响租约读请求。
 */
public class StoreVerticle extends VerticleBase {

  private static final Logger LOG = LoggerFactory.getLogger(StoreVerticle.class);

  private final StoreConfig config;
  private StoreManager storeManager;
  private WorkerExecutor ioExecutor;

  public StoreVerticle() {
    this.config = StoreConfig.fromConfig();
  }

  public StoreVerticle(StoreConfig config) {
    this.config = config;
  }

  @Override
  public Future<?> start() {
    try {
      Files.createDirectories(Path.of(config.dataDir()));
      RangeId setId = new RangeId(config.setIdBegin(), config.setIdSize());
      storeManager = new StoreManager(setId, config.dataDir());
      ioExecutor = vertx.createSharedWorkerExecutor("seqsvr-store-io-" + config.replicaId(), 1);

      // 共享地址（单副本客户端 / 兜底）
      registerConsumer(SeqSvrAddresses.STORE_LOAD_MAX_SEQS, this::onLoadMaxSeqs);
      registerConsumer(SeqSvrAddresses.STORE_SAVE_MAX_SEQ, this::onSaveMaxSeq);
      registerConsumer(SeqSvrAddresses.STORE_LOAD_ROUTE_TABLE, this::onLoadRouteTable);
      registerConsumer(SeqSvrAddresses.STORE_SAVE_ROUTE_TABLE, this::onSaveRouteTable);
      // 副本专属地址（NRW 多副本客户端）
      String replicaId = config.replicaId();
      registerConsumer(SeqSvrAddresses.storeReplicaAddress(replicaId, "loadMaxSeqsData"), this::onLoadMaxSeqs);
      registerConsumer(SeqSvrAddresses.storeReplicaAddress(replicaId, "saveMaxSeq"), this::onSaveMaxSeq);
      registerConsumer(SeqSvrAddresses.storeReplicaAddress(replicaId, "loadRouteTable"), this::onLoadRouteTable);
      registerConsumer(SeqSvrAddresses.storeReplicaAddress(replicaId, "saveRouteTable"), this::onSaveRouteTable);

      LOG.info("StoreVerticle started: replicaId={}, setId=[{},{}), sections={}, dataDir={}",
        config.replicaId(), config.setIdBegin(), config.setIdSize(), storeManager.getSectionCount(), config.dataDir());
      return Future.succeededFuture();
    } catch (IOException e) {
      LOG.error("Failed to start StoreVerticle", e);
      return Future.failedFuture(e);
    }
  }

  private void registerConsumer(String address, Handler<Message<Object>> handler) {
    vertx.eventBus().consumer(address, handler);
  }

  private void onLoadMaxSeqs(Message<Object> msg) {
    long[] maxSeqs = storeManager.getMaxSeqsData();
    JsonArray arr = new JsonArray();
    for (long v : maxSeqs) {
      arr.add(v);
    }
    msg.reply(new JsonObject()
      .put("setIdBegin", storeManager.getSetId().getIdBegin())
      .put("setIdSize", storeManager.getSetId().getSize())
      .put("maxSeqs", arr));
  }

  private void onSaveMaxSeq(Message<Object> msg) {
    JsonObject body = (JsonObject) msg.body();
    int id = body.getInteger("id");
    long maxSeq = body.getLong("maxSeq");
    ioExecutor.executeBlocking(() -> storeManager.setSectionMaxSeq(id, maxSeq), true)
      .onSuccess(aligned -> msg.reply(new JsonObject().put("v", aligned)))
      .onFailure(err -> {
        LOG.error("saveMaxSeq failed: id={} maxSeq={}", id, maxSeq, err);
        msg.fail(500, err.getMessage());
      });
  }

  private void onLoadRouteTable(Message<Object> msg) {
    msg.reply(JsonObject.mapFrom(storeManager.getCacheRouter()));
  }

  private void onSaveRouteTable(Message<Object> msg) {
    Router router = ((JsonObject) msg.body()).mapTo(Router.class);
    ioExecutor.executeBlocking(() -> {
        storeManager.saveCacheRouter(router);
        return Boolean.TRUE;
      }, true)
      .onSuccess(v -> msg.reply(new JsonObject().put("ok", true)))
      .onFailure(err -> {
        int code = err instanceof IllegalArgumentException ? 400 : 500;
        LOG.error("saveRouteTable failed: version={}", router.getVersion(), err);
        msg.fail(code, err.getMessage());
      });
  }

  @Override
  public Future<?> stop() {
    Future<Void> closeIo = ioExecutor != null ? ioExecutor.close() : Future.succeededFuture();
    return closeIo.eventually(() -> {
      if (storeManager != null) {
        try {
          storeManager.close();
        } catch (IOException e) {
          LOG.warn("Error closing StoreManager", e);
        }
      }
      LOG.info("StoreVerticle stopped: replicaId={}", config.replicaId());
      return Future.succeededFuture();
    });
  }
}
