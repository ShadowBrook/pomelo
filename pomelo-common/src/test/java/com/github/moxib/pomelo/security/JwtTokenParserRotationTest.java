package com.github.moxib.pomelo.security;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@DisplayName("JWT RS256/ES256 签发与 kid 密钥轮换")
class JwtTokenParserRotationTest {

  @Test
  @DisplayName("RS256 密钥轮换后新旧 kid 令牌均可验签，未知密钥签发令牌被拒")
  void supportsRs256KeyRotation() throws Exception {
    KeyPair k1 = generateRsa();
    KeyPair k2 = generateRsa();
    KeyPair rogue = generateRsa();
    Vertx vertx = Vertx.vertx();
    try {
      JwtTokenParser v1 = JwtTokenParser.fromOptions(vertx, new JWTAuthOptions()
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k1").setBuffer(toPem("PRIVATE KEY", k1.getPrivate().getEncoded())))
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k1").setBuffer(toPem("PUBLIC KEY", k1.getPublic().getEncoded()))),
        "RS256", "k1", 300);

      JwtTokenParser v2 = JwtTokenParser.fromOptions(vertx, new JWTAuthOptions()
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k2").setBuffer(toPem("PRIVATE KEY", k2.getPrivate().getEncoded())))
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k2").setBuffer(toPem("PUBLIC KEY", k2.getPublic().getEncoded())))
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k1").setBuffer(toPem("PUBLIC KEY", k1.getPublic().getEncoded()))),
        "RS256", "k2", 300);

      JwtTokenParser attacker = JwtTokenParser.fromOptions(vertx, new JWTAuthOptions()
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("RS256").setId("k1").setBuffer(toPem("PRIVATE KEY", rogue.getPrivate().getEncoded()))),
        "RS256", "k1", 300);

      String oldToken = v1.generate("1001", "alice", "Alice", "web");
      String newToken = v2.generate("1001", "alice", "Alice", "web");
      String forged = attacker.generate("1001", "alice", "Alice", "web");

      assertEquals("k1", v2.getKid(oldToken));
      assertEquals("k2", v2.getKid(newToken));

      JsonObject oldClaims = v2.validate(oldToken).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      JsonObject newClaims = v2.validate(newToken).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      JsonObject forgedClaims = v2.validate(forged).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

      assertNotNull(oldClaims);
      assertEquals(1001L, oldClaims.getLong("id"));
      assertNotNull(newClaims);
      assertEquals(1001L, newClaims.getLong("id"));
      assertNull(forgedClaims);
    } finally {
      vertx.close();
    }
  }

  @Test
  @DisplayName("ES256 签发与验签正常")
  void supportsEs256() throws Exception {
    KeyPair ec = generateEc();
    Vertx vertx = Vertx.vertx();
    try {
      JwtTokenParser parser = JwtTokenParser.fromOptions(vertx, new JWTAuthOptions()
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("ES256").setId("ec1").setBuffer(toPem("PRIVATE KEY", ec.getPrivate().getEncoded())))
        .addPubSecKey(new PubSecKeyOptions().setAlgorithm("ES256").setId("ec1").setBuffer(toPem("PUBLIC KEY", ec.getPublic().getEncoded()))),
        "ES256", "ec1", 300);

      String token = parser.generate("2002", "bob", "Bob", "ios");
      assertEquals("ec1", parser.getKid(token));
      JsonObject claims = parser.validate(token).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertNotNull(claims);
      assertEquals("bob", claims.getString("userName"));
    } finally {
      vertx.close();
    }
  }

  private static KeyPair generateRsa() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
    gen.initialize(2048);
    return gen.generateKeyPair();
  }

  private static KeyPair generateEc() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
    gen.initialize(new ECGenParameterSpec("secp256r1"));
    return gen.generateKeyPair();
  }

  private static String toPem(String type, byte[] encoded) {
    String b64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
    return "-----BEGIN " + type + "-----\n" + b64 + "\n-----END " + type + "-----\n";
  }
}
