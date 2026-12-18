package com.github.moxib.pomelo.logic.auth;

import com.github.moxib.pomelo.common.ErrorCode;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.logic.moderation.ModerationRepository;
import com.github.moxib.pomelo.logic.shared.WireResponder;
import com.github.moxib.pomelo.proto.auth.AuthProto;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.*;

public class AuthService {

  private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);

  private final Vertx vertx;
  private final ModerationRepository moderationRepo;

  public AuthService(Vertx vertx) {
    this(vertx, null);
  }

  public AuthService(Vertx vertx, ModerationRepository moderationRepo) {
    this.vertx = vertx;
    this.moderationRepo = moderationRepo;
  }

  public Future<ImMessage> process(ImMessage message) {
    try {
      int cmd = message.getCmd();
      if (cmd == CMD_AUTH_REQ_VALUE) return handleLogin(message);
      if (cmd == CMD_LOGOUT_REQ_VALUE) return handleLogout(message);
      return Future.succeededFuture(WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.BAD_REQUEST, "Unknown auth cmd"));
    } catch (Exception e) {
      LOG.error("Auth 处理失败", e);
      return Future.succeededFuture(WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.INTERNAL_ERROR, "认证处理失败，请稍后重试"));
    }
  }

  private Future<ImMessage> handleLogin(ImMessage message) {
    AuthProto.AuthReq req = WireResponder.parseBody(message, AuthProto.AuthReq.parser());
    String token = req.getToken();

    if (token == null || token.isEmpty()) {
      return Future.succeededFuture(WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.BAD_REQUEST, "token 不能为空"));
    }

    TokenService ts = TokenService.get(vertx);
    return ts.isBlacklisted(token).compose(blacklisted -> {
      if (blacklisted) {
        LOG.warn("Token 已被撤销");
        return Future.succeededFuture(WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.UNAUTHORIZED, "Token 已失效"));
      }
      return ts.validate(token).compose(claims -> {
        if (claims == null) {
          return Future.succeededFuture(WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.UNAUTHORIZED, "Token 无效"));
        }
        long id = claims.getLong("id", 0L);
        // 优先使用 numeric id claim（Snowflake），兼容旧 token 中 sub 为 NanoID 的情况
        String userId = id != 0 ? String.valueOf(id) : claims.getString("sub");
        String userName = claims.getString("userName");
        Future<ModerationRepository.BanInfo> banCheck = (moderationRepo != null && id > 0)
          ? moderationRepo.findActiveBan(id, System.currentTimeMillis()).recover(err -> Future.succeededFuture(null))
          : Future.succeededFuture(null);
        return banCheck.map(ban -> {
          if (ban != null) {
            LOG.warn("已封禁用户尝试建连认证: userId={}", userId);
            String msg = (ban.reason() == null || ban.reason().isBlank())
              ? "账号已被封禁" : "账号已被封禁：" + ban.reason();
            return WireResponder.error(message, CMD_AUTH_RESP_VALUE, ErrorCode.FORBIDDEN, msg);
          }
          LOG.info("登录成功: userId={} userName={}", userId, userName);
          AuthProto.AuthResp respBody = AuthProto.AuthResp.newBuilder()
            .setCode(0).setMessage("success").setUserId(id).build();
          return WireResponder.reply(message, CMD_AUTH_RESP_VALUE, respBody);
        });
      });
    });
  }

  private Future<ImMessage> handleLogout(ImMessage message) {
    String userId = WireResponder.userId(message);
    LOG.info("登出请求: userId={}", userId);

    String token = null;
    Map<String, String> headers = message.getVarHeaders();
    if (headers != null) token = headers.get("token");
    if (token != null && !token.isEmpty()) {
      // 等待黑名单写入完成再响应；失败记录 ERROR（token 在 TTL 内仍有效，需关注）
      return TokenService.get(vertx).blacklist(token)
        .onFailure(e -> LOG.error("登出黑名单写入失败，token 在 TTL 内仍有效: {}", e.getMessage()))
        .map(v -> logoutResponse(message));
    }
    return Future.succeededFuture(logoutResponse(message));
  }

  private ImMessage logoutResponse(ImMessage message) {
    AuthProto.LogoutResp respBody = AuthProto.LogoutResp.newBuilder()
      .setCode(0).setMessage("登出成功").build();
    return WireResponder.reply(message, CMD_LOGOUT_RESP_VALUE, respBody);
  }
}
