package com.github.moxib.pomelo.logic;

import com.github.moxib.pomelo.config.JwtTokenParser;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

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

}
