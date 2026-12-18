package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.mq.MqConfig;
import com.github.moxib.pomelo.mq.MqMessage;
import com.github.moxib.pomelo.mq.MqTransport;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.routing.PushCodec;
import com.github.moxib.pomelo.routing.PushEnvelope;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Logic-Server 推送路由器。
 * 集群模式按 SessionRouteTable 解析用户全部端型路由并逐一投递（web/android 各端
 * 同步收信）；目标端不在线（无路由）或所在节点已死时直接丢弃——推送只是降低在线
 * 收信延迟的优化，消息可靠性由 seq + ACK + PULL 离线同步保证，不做广播兜底。
 * 非集群单进程模式下经本地 EventBus 点对点投递给本进程 Gateway（信封不带端型，
 * Gateway 投递给该用户在本节点的全部端会话）。
 */
public class PushRouter {

  private static final Logger LOG = LoggerFactory.getLogger(PushRouter.class);

  // 单进程（非集群）模式的推送地址，与 MessageDispatcher 的本地 push consumer 对应
  static final String LOCAL_PUSH_ADDRESS = "gateway.push";

  private final Vertx vertx;
  private final SessionRouteTable routeTable;
  private final MqTransport mqTransport;
  private final String groupPushTopic;

  public PushRouter(Vertx vertx) {
    this(vertx, new SessionRouteTable(vertx), null, null);
  }

  public PushRouter(Vertx vertx, MqTransport mqTransport, String groupPushTopic) {
    this(vertx, new SessionRouteTable(vertx), mqTransport, groupPushTopic);
  }

  /** 显式注入路由表（供测试使用） */
  PushRouter(Vertx vertx, SessionRouteTable routeTable) {
    this(vertx, routeTable, null, null);
  }

  PushRouter(Vertx vertx, SessionRouteTable routeTable, MqTransport mqTransport, String groupPushTopic) {
    this.vertx = vertx;
    this.routeTable = routeTable;
    this.mqTransport = mqTransport;
    this.groupPushTopic = groupPushTopic;
  }

  /**
   * 推送消息（按端型扇出）。集群模式对用户的每个在线端型各投递一次（复制信封携带端型）；
   * 单进程模式本地投递一次。mode 标签：precise / dropped / local。
   * Prometheus 要求同名指标 tag key 一致，所有路径统一携带 reason（不适用时为 none）。
   */
  public void push(PushEnvelope env) {
    env.setSentAtEpochMs(System.currentTimeMillis());
    String targetUserId = env.getTargetUserId();
    if (!routeTable.isRoutingAvailable()) {
      PomeloMetrics.counter("im.push.delivery.total", "mode", "local", "reason", "none").increment();
      vertx.eventBus().send(LOCAL_PUSH_ADDRESS, PushCodec.encode(env));
      return;
    }
    routeTable.resolveAll(targetUserId)
      .onSuccess(routes -> {
        if (routes.isEmpty()) {
          PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "no_route").increment();
          LOG.debug("Push dropped (no_route): target={} cmd={}", targetUserId, env.getCmd());
          return;
        }
        for (Map.Entry<String, String> route : routes.entrySet()) {
          deliverToNode(env, route.getKey(), route.getValue(), targetUserId);
        }
      })
      .onFailure(e -> {
        LOG.warn("Route lookup failed for {}, push dropped (由客户端离线 PULL 补偿)", targetUserId, e);
        PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "lookup_failed").increment();
      });
  }

  /**
   * 批量推送（群聊/广播扇出用）：
   * <ul>
   *   <li>默认 {@code mq.type=eventbus}：直接调用 {@link #deliverBatchNow} 按 Gateway 节点聚合投递；</li>
   *   <li>开启 {@code mq.type=rocketmq}：先异步发往 RocketMQ Topic 削峰，发布失败时降级直推。</li>
   * </ul>
   */
  public void pushBatch(Collection<String> targetUserIds, int cmd, byte[] body) {
    if (targetUserIds == null || targetUserIds.isEmpty()) {
      return;
    }
    if (mqTransport != null
      && mqTransport.type() == MqConfig.MqType.ROCKETMQ
      && groupPushTopic != null
      && !groupPushTopic.isBlank()) {
      List<PushCodec.Target> targets = new ArrayList<>(targetUserIds.size());
      for (String uid : targetUserIds) {
        targets.add(new PushCodec.Target(uid, ""));
      }
      byte[] encoded = PushCodec.encodeBatch(cmd, body, System.currentTimeMillis(), targets).getBytes();
      mqTransport.publish(MqMessage.of(groupPushTopic, "c2g", "", encoded))
        .onFailure(e -> {
          LOG.warn("RocketMQ 群推入队失败，降级直推 ({} 人): {}", targetUserIds.size(), e.getMessage());
          deliverBatchNow(targetUserIds, cmd, body);
        });
      return;
    }
    deliverBatchNow(targetUserIds, cmd, body);
  }

  /**
   * 立即执行批量路由解析与按 Gateway 节点聚合投递（供 EventBus 直推与 RocketMQ 消费端共用）。
   */
  public Future<Void> deliverBatchNow(Collection<String> targetUserIds, int cmd, byte[] body) {
    if (targetUserIds == null || targetUserIds.isEmpty()) {
      return Future.succeededFuture();
    }
    if (!routeTable.isRoutingAvailable()) {
      for (String uid : targetUserIds) {
        push(new PushEnvelope(uid, cmd, body));
      }
      return Future.succeededFuture();
    }
    long sentAt = System.currentTimeMillis();
    return routeTable.resolveAllBatch(targetUserIds)
      .compose(userRoutes -> {
        int offlineCount = targetUserIds.size() - userRoutes.size();
        if (offlineCount > 0) {
          PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "no_route")
            .increment(offlineCount);
        }
        if (userRoutes.isEmpty()) {
          return Future.succeededFuture();
        }
        Map<String, List<PushCodec.Target>> byNode = new HashMap<>();
        Set<String> uniqueNodes = new HashSet<>();
        for (Map.Entry<String, Map<String, String>> entry : userRoutes.entrySet()) {
          String uid = entry.getKey();
          for (Map.Entry<String, String> r : entry.getValue().entrySet()) {
            String platform = r.getKey();
            String nodeId = r.getValue();
            uniqueNodes.add(nodeId);
            byNode.computeIfAbsent(nodeId, k -> new ArrayList<>())
              .add(new PushCodec.Target(uid, platform));
          }
        }
        List<String> nodeList = new ArrayList<>(uniqueNodes);
        List<Future<Boolean>> checks = new ArrayList<>(nodeList.size());
        for (String nodeId : nodeList) {
          checks.add(routeTable.isNodeAlive(nodeId));
        }
        return Future.all(checks).map(cf -> {
          for (int i = 0; i < nodeList.size(); i++) {
            String nodeId = nodeList.get(i);
            List<PushCodec.Target> targets = byNode.get(nodeId);
            boolean alive = Boolean.TRUE.equals(cf.resultAt(i));
            if (alive) {
              PomeloMetrics.counter("im.push.delivery.total", "mode", "precise", "reason", "none")
                .increment(targets.size());
              String addr = "gateway.push." + nodeId;
              if (targets.size() == 1) {
                PushCodec.Target t = targets.get(0);
                PushEnvelope env = new PushEnvelope(t.userId(), cmd, body);
                env.setSentAtEpochMs(sentAt);
                env.setTargetPlatform(t.platform());
                vertx.eventBus().send(addr, PushCodec.encode(env));
              } else {
                vertx.eventBus().send(addr, PushCodec.encodeBatch(cmd, body, sentAt, targets));
              }
            } else {
              PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "dead_node")
                .increment(targets.size());
              for (PushCodec.Target t : targets) {
                routeTable.unregister(t.userId(), t.platform(), nodeId);
              }
            }
          }
          return (Void) null;
        });
      })
      .recover(e -> {
        LOG.warn("Batch route lookup failed for {} users, push dropped", targetUserIds.size(), e);
        PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "lookup_failed")
          .increment(targetUserIds.size());
        return Future.succeededFuture();
      });
  }

  /**
   * 投递到单个端型所在节点。路由指向的节点已死（gateway 崩溃）时连接随节点消亡，
   * 用户在该端型上必然离线：条件清理残留路由并丢弃。
   */
  private void deliverToNode(PushEnvelope env, String platform, String nodeId, String targetUserId) {
    routeTable.isNodeAlive(nodeId).onSuccess(alive -> {
      if (alive) {
        // 精确路由到存活的 Gateway 节点（信封复制并携带端型，gateway 据此选会话）
        PomeloMetrics.counter("im.push.delivery.total", "mode", "precise", "reason", "none").increment();
        String addr = "gateway.push." + nodeId;
        vertx.eventBus().send(addr, PushCodec.encode(env.forPlatform(platform)));
        LOG.debug("Push sent: target={} platform={} node={} cmd={}",
          targetUserId, platform, nodeId, env.getCmd());
      } else {
        // 仅当路由仍指向该死节点时清理，避免误删用户刚迁移到新节点的路由
        routeTable.unregister(targetUserId, platform, nodeId);
        PomeloMetrics.counter("im.push.delivery.total", "mode", "dropped", "reason", "dead_node").increment();
        LOG.debug("Push dropped (dead_node): target={} platform={} cmd={}",
          targetUserId, platform, env.getCmd());
      }
    });
  }
}
