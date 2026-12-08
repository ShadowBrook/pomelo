package com.github.moxib.pomelo.logic.service;

import com.github.moxib.pomelo.config.SessionRouteTable;
import io.vertx.core.Future;

import java.util.List;
import java.util.Map;

/**
 * 判断 AI 账号当前是否有在线会话。
 * 路由表条目没有 TTL（断连时删除、节点死亡靠心跳兜底），所以「有条目」还要再确认
 * 节点存活，避免死节点残留导致误判在线、双方都不回复。
 */
public interface BotPresence {

  Future<Boolean> isOnline(long botId);

  /** 生产实现：集群路由表 + 节点存活 */
  static BotPresence from(SessionRouteTable routes) {
    return botId -> {
      if (!routes.isRoutingAvailable()) {
        // 单机形态没有跨进程路由：一律视为离线，交给服务端代答（bot 进程此时也连不到本节点）
        return Future.succeededFuture(false);
      }
      return routes.resolveAll(String.valueOf(botId)).compose(map -> anyNodeAlive(routes, map));
    };
  }

  private static Future<Boolean> anyNodeAlive(SessionRouteTable routes, Map<String, String> routesByPlatform) {
    if (routesByPlatform == null || routesByPlatform.isEmpty()) {
      return Future.succeededFuture(false);
    }
    List<String> nodes = routesByPlatform.values().stream().distinct().toList();
    Future<Boolean> acc = Future.succeededFuture(false);
    for (String node : nodes) {
      acc = acc.compose(alive -> alive
        ? Future.succeededFuture(true)
        : routes.isNodeAlive(node));
    }
    return acc;
  }

  /** 常在线/常离线（测试与运维开关用） */
  static BotPresence fixed(boolean online) {
    return botId -> Future.succeededFuture(online);
  }
}
