package com.github.moxib.pomelo.logic.infrastructure;

import io.vertx.core.Future;

import java.util.List;

/**
 * 好友关系读侧仓储（im_friend + im_user 联表查询）。
 */
public interface FriendRepository {

  record FriendSummary(
    long id,
    String userName,
    String nickname,
    String avatar,
    String signature,
    int status,
    long timestamp
  ) {}

  Future<List<FriendSummary>> listAcceptedFriends(long userId);

  Future<List<FriendSummary>> listPendingRequests(long userId);
}
