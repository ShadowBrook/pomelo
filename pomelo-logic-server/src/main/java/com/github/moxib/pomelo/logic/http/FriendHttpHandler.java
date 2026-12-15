package com.github.moxib.pomelo.logic.http;

import com.github.moxib.pomelo.config.JwtTokenParser;
import com.github.moxib.pomelo.config.SessionRouteTable;
import com.github.moxib.pomelo.logic.infrastructure.FriendRepository;
import com.github.moxib.pomelo.logic.service.MediaUrlSigner;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.github.moxib.pomelo.logic.http.HttpApiSupport.fail;
import static com.github.moxib.pomelo.logic.http.HttpApiSupport.loginUserId;
import static com.github.moxib.pomelo.logic.http.HttpApiSupport.ok;

/**
 * 好友列表与待处理申请 HTTP 处理器（含批量在线状态探测）。
 */
public class FriendHttpHandler {

  private final FriendRepository friendRepo;
  private final JwtTokenParser jwtParser;
  private final SessionRouteTable routeTable;
  private final MediaUrlSigner mediaUrlSigner;

  public FriendHttpHandler(
      FriendRepository friendRepo,
      JwtTokenParser jwtParser,
      SessionRouteTable routeTable,
      MediaUrlSigner mediaUrlSigner) {
    this.friendRepo = friendRepo;
    this.jwtParser = jwtParser;
    this.routeTable = routeTable;
    this.mediaUrlSigner = mediaUrlSigner;
  }

  public void mount(Router router) {
    router.get("/api/friends").handler(this::friends);
    router.get("/api/friends/pending").handler(this::pending);
  }

  private void friends(RoutingContext ctx) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(id -> friendRepo.listAcceptedFriends(id)
        .compose(list -> buildFriendListWithOnline(list, "friended_at")
          .map(arr -> new JsonObject().put("friends", arr)))
        .onSuccess(json -> ok(ctx, 200, json))
        .onFailure(e -> fail(ctx, 500, "查询失败")))
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private void pending(RoutingContext ctx) {
    loginUserId(jwtParser, ctx.request().getHeader("Authorization"))
      .onSuccess(id -> friendRepo.listPendingRequests(id)
        .compose(list -> buildFriendListWithOnline(list, "requested_at")
          .map(arr -> new JsonObject().put("pending", arr)))
        .onSuccess(json -> ok(ctx, 200, json))
        .onFailure(e -> fail(ctx, 500, "查询失败")))
      .onFailure(e -> fail(ctx, 401, e.getMessage()));
  }

  private Future<JsonArray> buildFriendListWithOnline(
      List<FriendRepository.FriendSummary> items, String timeField) {
    List<String> ids = new ArrayList<>(items.size());
    for (FriendRepository.FriendSummary item : items) {
      ids.add(String.valueOf(item.id()));
    }
    return batchIsOnline(ids).map(onlineList -> {
      JsonArray arr = new JsonArray();
      for (int i = 0; i < items.size(); i++) {
        FriendRepository.FriendSummary item = items.get(i);
        arr.add(new JsonObject()
          .put("userId", ids.get(i))
          .put("userName", item.userName())
          .put("nickname", item.nickname())
          .put("avatar", mediaUrlSigner.signAvatar(item.avatar()))
          .put("signature", item.signature())
          .put("status", item.status())
          .put("online", onlineList.get(i))
          .put(timeField, item.timestamp()));
      }
      return arr;
    });
  }

  private Future<List<Boolean>> batchIsOnline(List<String> userIds) {
    if (userIds == null || userIds.isEmpty()) {
      return Future.succeededFuture(List.of());
    }
    Map<String, Future<Boolean>> nodeAliveMemo = new HashMap<>();
    List<Future<Boolean>> futures = new ArrayList<>(userIds.size());
    for (String uid : userIds) {
      futures.add(isOnline(uid, nodeAliveMemo));
    }
    return Future.all(futures).map(cf -> {
      List<Boolean> result = new ArrayList<>(futures.size());
      for (int i = 0; i < futures.size(); i++) {
        result.add(cf.<Boolean>resultAt(i));
      }
      return result;
    });
  }

  private Future<Boolean> isOnline(String userId, Map<String, Future<Boolean>> nodeAliveMemo) {
    return routeTable.resolveAll(userId)
      .compose(routes -> {
        if (routes.isEmpty()) {
          return Future.succeededFuture(false);
        }
        List<Future<Boolean>> checks = new ArrayList<>(routes.size());
        for (String nodeId : routes.values()) {
          checks.add(nodeAliveMemo.computeIfAbsent(nodeId, routeTable::isNodeAlive));
        }
        return Future.all(checks).map(cf -> {
          for (int i = 0; i < cf.size(); i++) {
            if (cf.<Boolean>resultAt(i)) {
              return true;
            }
          }
          return false;
        });
      })
      .recover(e -> Future.succeededFuture(false));
  }
}
