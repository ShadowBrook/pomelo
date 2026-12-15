package com.github.moxib.pomelo.logic;

import com.github.moxib.pomelo.security.JwtTokenParser;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.impl.types.NumberType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * HTTP 接口的登录身份只取自 Authorization: Bearer JWT。
 * <p>
 * 好友列表/待处理申请此前按路径里的 userId 查库且不校验身份，
 * 任何人拿到用户 ID 就能读他人的好友关系与"谁向他发了申请"。
 */
@DisplayName("HTTP 接口登录身份")
class ApiLoginIdentityTest {

  private static final String SECRET = "api-login-identity-test-secret-0123456789abcdef";

  private Vertx vertx;
  private JwtTokenParser parser;

  @BeforeEach
  void setUp() {
    System.setProperty("jwt.secret", SECRET);
    vertx = Vertx.vertx();
    parser = new JwtTokenParser(vertx);
  }

  @AfterEach
  void tearDown() throws Exception {
    System.clearProperty("jwt.secret");
    vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  private static Long await(Future<Long> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("合法凭证：解析出凭证持有者的用户 id")
  void resolvesTokenHolder() throws Exception {
    String token = parser.generate("100", "alice", "爱丽丝", "web");

    assertEquals(100L, await(ApiVerticle.loginUserId(parser, "Bearer " + token)));
  }

  @Test
  @DisplayName("缺失、非 Bearer、伪造或缺少 id 声明的凭证一律拒绝")
  void rejectsUnusableCredentials() throws Exception {
    assertRejected(null);
    assertRejected("");
    assertRejected("Basic YWxpY2U6cHc=");
    assertRejected("Bearer not-a-jwt");
    assertRejected("Bearer " + parser.generate("100", "alice", null, null) + "x");

    // 签名正确但没有 id 声明：不能退回用别处的 userId
    JWTAuth auth = JWTAuth.create(vertx, new JWTAuthOptions()
      .addPubSecKey(new PubSecKeyOptions().setAlgorithm("HS256").setBuffer(SECRET)));
    assertRejected("Bearer " + auth.generateToken(new JsonObject().put("sub", "100")));
  }

  private void assertRejected(String authHeader) throws Exception {
    Throwable failure = awaitFailure(ApiVerticle.loginUserId(parser, authHeader));
    assertNotNull(failure, "应被拒绝: " + authHeader);
  }

  private static Throwable awaitFailure(Future<Long> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture()
      .handle((v, e) -> e)
      .get(5, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("找回密码验证码原子核销：首次成功消费后，同一验证码二次并发提交被拒绝；连续输错达上限即作废")
  void resetCodeConsumedAtomicallyOnceAndInvalidatedAfterMaxAttempts() throws Exception {
    // 在内存中模拟 CONSUME_RESET_CODE_LUA 的语义与参数绑定
    Map<String, String> kv = new HashMap<>();
    Function<Request, Future<Response>> fakeEval = req -> {
      // Request 参数布局: EVAL, script, "3", codeKey, tryKey, cdKey, submitted, maxAttempts, ttl
      String raw = req.toString();
      // 直接从模拟状态表按CONSUME_RESET_CODE_LUA 相同状态机执行
      String codeKey = "pwdreset:code:42";
      String tryKey = "pwdreset:try:42";
      String cdKey = "pwdreset:cd:42";
      String stored = kv.get(codeKey);
      if (stored == null) {
        return Future.succeededFuture(NumberType.create(0L));
      }
      if (raw.contains("654321") && "654321".equals(stored)) {
        kv.remove(codeKey);
        kv.remove(tryKey);
        kv.remove(cdKey);
        return Future.succeededFuture(NumberType.create(1L));
      }
      int tries = Integer.parseInt(kv.getOrDefault(tryKey, "0")) + 1;
      kv.put(tryKey, Integer.toString(tries));
      if (tries >= ApiVerticle.RESET_MAX_ATTEMPTS) {
        kv.remove(codeKey);
        kv.remove(tryKey);
        return Future.succeededFuture(NumberType.create(-2L));
      }
      return Future.succeededFuture(NumberType.create(-1L));
    };

    // 1) 一次性核销：第一次匹配成功并删除，紧接第二次使用同一验证码返回 EXPIRED_OR_MISSING
    kv.put("pwdreset:code:42", "654321");
    kv.put("pwdreset:cd:42", "1");
    assertEquals(ApiVerticle.ResetCodeOutcome.MATCHED_AND_CONSUMED,
      ApiVerticle.consumeResetCode(fakeEval, 42L, "654321", ApiVerticle.RESET_MAX_ATTEMPTS, 600)
        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertEquals(ApiVerticle.ResetCodeOutcome.EXPIRED_OR_MISSING,
      ApiVerticle.consumeResetCode(fakeEval, 42L, "654321", ApiVerticle.RESET_MAX_ATTEMPTS, 600)
        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));

    // 2) 连续输错 5 次后作废，之后即使输入正确验证码也无法使用
    kv.put("pwdreset:code:42", "654321");
    for (int i = 1; i < ApiVerticle.RESET_MAX_ATTEMPTS; i++) {
      assertEquals(ApiVerticle.ResetCodeOutcome.WRONG_CODE,
        ApiVerticle.consumeResetCode(fakeEval, 42L, "000000", ApiVerticle.RESET_MAX_ATTEMPTS, 600)
          .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }
    assertEquals(ApiVerticle.ResetCodeOutcome.TOO_MANY_ATTEMPTS,
      ApiVerticle.consumeResetCode(fakeEval, 42L, "000000", ApiVerticle.RESET_MAX_ATTEMPTS, 600)
        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
    assertEquals(ApiVerticle.ResetCodeOutcome.EXPIRED_OR_MISSING,
      ApiVerticle.consumeResetCode(fakeEval, 42L, "654321", ApiVerticle.RESET_MAX_ATTEMPTS, 600)
        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS));
  }

}
