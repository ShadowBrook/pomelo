package com.github.moxib.pomelo.routing;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.runtime.ClusterHelper;
import io.github.shadowbrook.RedisClusterManager;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.core.shareddata.AsyncMap;
import io.vertx.core.spi.cluster.NodeInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户端型 → Gateway 节点路由表（基于分布式 Map）。
 *
 * 路由键为 {@code userId:platform}（端型槽位）：同端型互斥（后登录踢先登录，
 * 由 Gateway 在 AUTH 时执行），跨端型共存（web/android 同时在线，推送按端型扇出）。
 *
 * 节点身份直接复用 cluster manager 的 nodeId：节点存活由 CM 自身的 nodeInfo 目录
 * （TTL + 周期续期）统一维护，本类不再单独写存活标记、不再自建心跳。
 * Logic-Server 推送前查询目标节点 + 校验节点存活，精确路由到具体 Gateway；
 * 节点已死或查不到时推送直接丢弃（离线消息由客户端上线后 PULL 同步），不再广播兜底。
 */
public class SessionRouteTable {

  private static final Logger LOG = LoggerFactory.getLogger(SessionRouteTable.class);

  private static final String MAP_NAME = "__pomelo.session-routes";
  private static final int MAX_CAS_RETRIES = 8;

  /** 已知端型槽位（AUTH_REQ.platform，小写）。resolveAll 按此枚举扇出。 */
  public static final String PLATFORM_WEB = "web";
  public static final String PLATFORM_ANDROID = "android";
  public static final String PLATFORM_IOS = "ios";
  /** 未上报平台的客户端归入 unknown 槽位（互斥行为等价旧的单会话策略） */
  public static final String PLATFORM_UNKNOWN = "unknown";

  public static final List<String> PLATFORMS =
    List.of(PLATFORM_WEB, PLATFORM_ANDROID, PLATFORM_IOS, PLATFORM_UNKNOWN);

  private record LivenessEntry(boolean alive, long expiresAtMs) {}

  private final Vertx vertx;
  private final RedisClusterManager clusterManager;
  private final String nodeId;
  private final long nodeLivenessCacheMs;
  private final ConcurrentHashMap<String, LivenessEntry> livenessCache = new ConcurrentHashMap<>();
  private volatile AsyncMap<String, String> map;

  /**
   * 默认构造：集群模式下复用 {@link ClusterHelper} 创建的 cluster manager 的节点身份。
   * 非集群模式或无 CM 时退化为随机 ID（路由表整体 no-op）。
   */
  public SessionRouteTable(Vertx vertx) {
    this(vertx, vertx.isClustered() ? ClusterHelper.clusterManager().orElse(null) : null);
  }

  /** 显式注入 cluster manager（供测试或自定义集群装配使用）。 */
  public SessionRouteTable(Vertx vertx, RedisClusterManager clusterManager) {
    this.vertx = vertx;
    this.clusterManager = clusterManager;
    String cmNodeId = clusterManager != null ? clusterManager.getNodeId() : null;
    this.nodeId = cmNodeId != null ? cmNodeId : UUID.randomUUID().toString();
    this.nodeLivenessCacheMs = ConfigHolder.getLong("routing.nodeLivenessCacheMs", 2_000L);
  }

  /** 本 Gateway 节点 ID */
  public String getNodeId() {
    return nodeId;
  }

  /** 规范化端型：小写、去空白；空值归入 unknown 槽位 */
  public static String normalizePlatform(String platform) {
    if (platform == null) {
      return PLATFORM_UNKNOWN;
    }
    String p = platform.trim().toLowerCase();
    return p.isEmpty() ? PLATFORM_UNKNOWN : p;
  }

  /** 路由键：userId:platform */
  public static String routeKey(String userId, String platform) {
    return userId + ":" + normalizePlatform(platform);
  }

  /** 获取分布式 Map，lazy init */
  private Future<AsyncMap<String, String>> getMap() {
    if (map != null) {
      return Future.succeededFuture(map);
    }
    return vertx.sharedData().<String, String>getClusterWideMap(MAP_NAME)
      .onSuccess(m -> map = m);
  }

  /**
   * 集群路由是否可用（集群模式且 cluster manager 就绪）。
   * 为 false 时路由表整体 no-op（register/resolve/unregister 均不生效），
   * PushRouter 据此改走本地 EventBus 点对点投递。
   */
  public boolean isRoutingAvailable() {
    return vertx.isClustered() && clusterManager != null;
  }

  // ---- 节点存活 ----

  /**
   * 查询节点是否存活。带短 TTL 本地缓存（默认 2s，routing.nodeLivenessCacheMs），
   * 避免每次推送都向 cluster manager 发起一次 Redis RTT。
   * 节点崩溃后条目过期即视为死亡。
   * @return 非集群模式、无 CM 或节点不在目录中时为 false
   */
  public Future<Boolean> isNodeAlive(String nodeId) {
    if (!vertx.isClustered() || clusterManager == null || nodeId == null) {
      return Future.succeededFuture(false);
    }
    long now = System.currentTimeMillis();
    if (nodeLivenessCacheMs > 0) {
      LivenessEntry cached = livenessCache.get(nodeId);
      if (cached != null && now < cached.expiresAtMs()) {
        return Future.succeededFuture(cached.alive());
      }
    }
    Promise<NodeInfo> promise = Promise.promise();
    clusterManager.getNodeInfo(nodeId, promise);
    // 目录中没有该节点时 CM 以失败结束（Not a member of the cluster）
    return promise.future().map(Objects::nonNull).otherwise(false).onSuccess(alive -> {
      if (nodeLivenessCacheMs > 0) {
        livenessCache.put(nodeId, new LivenessEntry(alive, System.currentTimeMillis() + nodeLivenessCacheMs));
      }
    });
  }

  // ---- 路由条目 ----

  /**
   * 用户端型上线：单用户全部端型合并为一条 JSON 记录（key = userId），
   * 通过 putIfAbsent / replaceIfPresent CAS 更新，保证多端并发上线不互相覆盖，
   * 且 {@link #resolveAll(String)} 只需 1 次 RTT（原为 4 次）。
   */
  public Future<Void> register(String userId, String platform) {
    if (!vertx.isClustered() || userId == null) {
      return Future.succeededFuture();
    }
    String normalized = normalizePlatform(platform);
    return getMap().compose(m -> registerWithCas(m, userId, normalized, 0))
      .onSuccess(v -> LOG.debug("Route registered: {}:{} → {}", userId, normalized, nodeId))
      .onFailure(e -> LOG.warn("Failed to register route: {}:{} → {}", userId, normalized, nodeId, e));
  }

  private Future<Void> registerWithCas(AsyncMap<String, String> m, String userId, String platform, int attempt) {
    return m.get(userId).compose(raw -> {
      JsonObject routes = parseRoutesJson(raw);
      routes.put(platform, nodeId);
      String updated = routes.encode();
      if (raw == null) {
        return m.putIfAbsent(userId, updated).compose(prev -> {
          if (prev == null) {
            return Future.succeededFuture();
          }
          if (attempt + 1 < MAX_CAS_RETRIES) {
            return registerWithCas(m, userId, platform, attempt + 1);
          }
          return m.put(userId, updated);
        });
      }
      return m.replaceIfPresent(userId, raw, updated).compose(replaced -> {
        if (Boolean.TRUE.equals(replaced)) {
          return Future.succeededFuture();
        }
        if (attempt + 1 < MAX_CAS_RETRIES) {
          return registerWithCas(m, userId, platform, attempt + 1);
        }
        return m.put(userId, updated);
      });
    });
  }

  /**
   * 用户端型离线：删除本节点登记的路由条目。
   * 仅当条目仍指向本节点时才移除——用户顶号迁移到其他节点后，
   * 旧节点迟到的断连清理不会误删新节点写入的路由。
   */
  public Future<Void> unregister(String userId, String platform) {
    return unregister(userId, platform, nodeId);
  }

  /**
   * 条件删除路由：仅当条目当前指向 expectedNodeId 时移除。
   * 供 PushRouter 清理死节点残留路由使用（expectedNodeId 为解析出的死节点）。
   */
  public Future<Void> unregister(String userId, String platform, String expectedNodeId) {
    if (!vertx.isClustered() || userId == null) {
      return Future.succeededFuture();
    }
    String normalized = normalizePlatform(platform);
    return getMap().compose(m -> unregisterWithCas(m, userId, normalized, expectedNodeId, 0))
      .onSuccess(v -> LOG.debug("Route removed (if owned): {}:{} → {}", userId, normalized, expectedNodeId))
      .onFailure(e -> LOG.warn("Failed to remove route: {}:{} → {}", userId, normalized, expectedNodeId, e));
  }

  private Future<Void> unregisterWithCas(AsyncMap<String, String> m, String userId,
                                         String platform, String expectedNodeId, int attempt) {
    return m.get(userId).compose(raw -> {
      if (raw == null) {
        return Future.succeededFuture();
      }
      JsonObject routes = parseRoutesJson(raw);
      String current = routes.getString(platform);
      if (!Objects.equals(current, expectedNodeId)) {
        return Future.succeededFuture();
      }
      routes.remove(platform);
      Future<Boolean> op = routes.isEmpty()
        ? m.removeIfPresent(userId, raw)
        : m.replaceIfPresent(userId, raw, routes.encode());
      return op.compose(done -> {
        if (Boolean.TRUE.equals(done) || attempt + 1 >= MAX_CAS_RETRIES) {
          return Future.succeededFuture();
        }
        return unregisterWithCas(m, userId, platform, expectedNodeId, attempt + 1);
      });
    });
  }

  /**
   * 查询用户某端型所在 Gateway 节点 ID。
   * @return nodeId，或 null（未找到）
   */
  public Future<String> resolve(String userId, String platform) {
    if (!vertx.isClustered() || userId == null) {
      return Future.succeededFuture(null);
    }
    String normalized = normalizePlatform(platform);
    return resolveAll(userId).map(routes -> routes.get(normalized));
  }

  /**
   * 查询用户全部端型的路由（单次 RTT 读取用户聚合条目）。
   * @return platform → nodeId（仅含实际存在的条目）
   */
  public Future<Map<String, String>> resolveAll(String userId) {
    if (!vertx.isClustered() || userId == null) {
      return Future.succeededFuture(Map.of());
    }
    return getMap().compose(m -> m.get(userId)).map(raw -> {
      if (raw == null || raw.isEmpty()) {
        return Map.of();
      }
      JsonObject obj = parseRoutesJson(raw);
      Map<String, String> routes = new HashMap<>(obj.size());
      for (Map.Entry<String, Object> entry : obj) {
        if (entry.getValue() instanceof String node && !node.isEmpty()) {
          routes.put(entry.getKey(), node);
        }
      }
      return routes;
    });
  }

  private static JsonObject parseRoutesJson(String raw) {
    if (raw == null || raw.isEmpty()) {
      return new JsonObject();
    }
    try {
      return new JsonObject(raw);
    } catch (Exception e) {
      return new JsonObject();
    }
  }

  /**
   * 批量查询多个用户的全部端型路由（群聊聚合推送用）。
   * @return userId → (platform → nodeId)
   */
  public Future<Map<String, Map<String, String>>> resolveAllBatch(Collection<String> userIds) {
    if (!isRoutingAvailable() || userIds == null || userIds.isEmpty()) {
      return Future.succeededFuture(Map.of());
    }
    List<String> list = new ArrayList<>(userIds);
    List<Future<Map<String, String>>> lookups = new ArrayList<>(list.size());
    for (String uid : list) {
      lookups.add(resolveAll(uid));
    }
    return Future.all(lookups).map(cf -> {
      Map<String, Map<String, String>> result = new HashMap<>(list.size());
      for (int i = 0; i < list.size(); i++) {
        Map<String, String> routes = cf.resultAt(i);
        if (routes != null && !routes.isEmpty()) {
          result.put(list.get(i), routes);
        }
      }
      return result;
    });
  }
}
