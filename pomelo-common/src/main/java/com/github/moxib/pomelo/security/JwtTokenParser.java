package com.github.moxib.pomelo.security;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.JWTOptions;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.authentication.TokenCredentials;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * JWT 验签与解析（默认 HS256，支持 RS256 / ES256 与基于 {@code kid} 的多密钥平滑轮换）。
 * gateway 与 logic 共用同一实现，避免各自维护 JWTAuth 配置。
 * 仅负责签名验证与 claims 解析/签发；黑名单与 Refresh Token 在 logic 侧（TokenService）。
 */
public class JwtTokenParser {

  private static final Logger LOG = LoggerFactory.getLogger(JwtTokenParser.class);

  /** 仓库内置开发密钥；不可用于对外部署 */
  public static final String DEV_DEFAULT_SECRET = "pomelo-dev-secret-change-in-production";

  private static final Set<String> SUPPORTED_ALGS = Set.of("HS256", "RS256", "ES256");

  private final JWTAuth jwtAuth;
  private final String algorithm;
  private final String activeKid;
  private final int tokenTtlSeconds;

  public JwtTokenParser(Vertx vertx) {
    this.tokenTtlSeconds = ConfigHolder.getInt("jwt.ttlSeconds", 86400);
    String configuredAlg = ConfigHolder.getString("jwt.algorithm", "HS256");
    this.algorithm = configuredAlg == null || configuredAlg.isBlank()
      ? "HS256" : configuredAlg.trim().toUpperCase(Locale.ROOT);
    if (!SUPPORTED_ALGS.contains(this.algorithm)) {
      throw new IllegalStateException("不支持的 jwt.algorithm: " + this.algorithm + "（仅支持 HS256/RS256/ES256）");
    }
    String kid = ConfigHolder.getString("jwt.activeKid", "");
    this.activeKid = kid != null && !kid.isBlank() ? kid.trim() : null;
    JWTAuthOptions options = buildAuthOptions(this.algorithm, this.activeKid);
    this.jwtAuth = JWTAuth.create(vertx, options);
  }

  private JwtTokenParser(Vertx vertx, JWTAuthOptions options, String algorithm, String activeKid, int tokenTtlSeconds) {
    this.jwtAuth = JWTAuth.create(vertx, options);
    this.algorithm = algorithm;
    this.activeKid = activeKid;
    this.tokenTtlSeconds = tokenTtlSeconds;
  }

  /** 供单测直接构造（如验证 RS256/ES256 密钥轮换） */
  public static JwtTokenParser fromOptions(
      Vertx vertx,
      JWTAuthOptions options,
      String algorithm,
      String activeKid,
      int tokenTtlSeconds) {
    return new JwtTokenParser(vertx, options, algorithm, activeKid, tokenTtlSeconds);
  }

  private static JWTAuthOptions buildAuthOptions(String algorithm, String activeKid) {
    JWTAuthOptions options = new JWTAuthOptions();
    if ("HS256".equals(algorithm)) {
      String secret = ConfigHolder.getString("jwt.secret", DEV_DEFAULT_SECRET);
      requireUsableSecret(secret);
      PubSecKeyOptions primary = new PubSecKeyOptions().setAlgorithm("HS256").setBuffer(secret);
      if (activeKid != null) {
        primary.setId(activeKid);
      }
      options.addPubSecKey(primary);
    } else {
      String privateKey = readKeyMaterial(ConfigHolder.getString("jwt.privateKey", ""));
      String publicKey = readKeyMaterial(ConfigHolder.getString("jwt.publicKey", ""));
      if ((privateKey == null || privateKey.isBlank()) && (publicKey == null || publicKey.isBlank())) {
        throw new IllegalStateException(
          "jwt.algorithm=" + algorithm + " 必须配置 jwt.privateKey 或 jwt.publicKey（PEM 内容或文件路径）");
      }
      if (privateKey != null && !privateKey.isBlank()) {
        PubSecKeyOptions priv = new PubSecKeyOptions().setAlgorithm(algorithm).setBuffer(privateKey);
        if (activeKid != null) {
          priv.setId(activeKid);
        }
        options.addPubSecKey(priv);
      }
      if (publicKey != null && !publicKey.isBlank()) {
        PubSecKeyOptions pub = new PubSecKeyOptions().setAlgorithm(algorithm).setBuffer(publicKey);
        if (activeKid != null) {
          pub.setId(activeKid);
        }
        options.addPubSecKey(pub);
      }
    }
    appendVerifyKeys(options, algorithm);
    return options;
  }

  private static void appendVerifyKeys(JWTAuthOptions options, String algorithm) {
    String raw = ConfigHolder.getString("jwt.verifyKeys", "");
    if (raw == null || raw.isBlank()) {
      return;
    }
    JsonObject map = new JsonObject(raw.trim());
    for (String kid : map.fieldNames()) {
      String val = map.getString(kid);
      if (val == null || val.isBlank()) {
        continue;
      }
      String material = "HS256".equals(algorithm) ? val : readKeyMaterial(val);
      if (material != null && !material.isBlank()) {
        options.addPubSecKey(new PubSecKeyOptions()
          .setAlgorithm(algorithm)
          .setId(kid)
          .setBuffer(material));
      }
    }
  }

  private static String readKeyMaterial(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String trimmed = value.trim();
    if (trimmed.contains("-----BEGIN ")) {
      return trimmed;
    }
    Path path = Path.of(trimmed);
    if (Files.isRegularFile(path)) {
      try {
        return Files.readString(path, StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new IllegalStateException("读取 JWT 密钥文件失败: " + trimmed, e);
      }
    }
    return trimmed;
  }

  /**
   * 拒绝用仓库内置密钥启动。HS256 是对称算法，密钥即签发权——任何拿到仓库的人
   * 都能为任意 userId 签发合法 token，完成完整账户冒充。
   */
  private static void requireUsableSecret(String secret) {
    boolean builtIn = secret == null || secret.isBlank() || DEV_DEFAULT_SECRET.equals(secret);
    if (!builtIn) {
      return;
    }
    if (!ConfigHolder.getBoolean("jwt.allowDefaultSecret", false)) {
      throw new IllegalStateException(
        "jwt.secret 缺失或仍是仓库内置开发密钥，拒绝启动：请注入 POMELO_JWT_SECRET；"
          + "仅本地开发可设置 jwt.allowDefaultSecret=true");
    }
    LOG.warn("JWT 正在使用仓库内置开发密钥，该密钥公开可见，禁止用于对外部署");
  }

  public String getAlgorithm() {
    return algorithm;
  }

  public int getTokenTtlSeconds() {
    return tokenTtlSeconds;
  }

  /** 验签并解析 token，成功返回完整 claims（sub=userId, id, userName, nickname） */
  public Future<JsonObject> validate(String token) {
    Promise<JsonObject> promise = Promise.promise();
    jwtAuth.authenticate(new TokenCredentials(token))
      .onSuccess(user -> promise.complete(user.principal()))
      .onFailure(e -> {
        LOG.debug("Token 验证失败: {}", e.getMessage());
        promise.complete(null);
      });
    return promise.future();
  }

  /** 签发 token（含身份信息，用于登录场景，避免二次查 DB） */
  public String generate(String userId, String userName, String nickname, String platform) {
    JsonObject claims = new JsonObject()
      .put("sub", userId)
      .put("id", Long.parseLong(userId))
      .put("jti", UUID.randomUUID().toString().replace("-", ""));
    if (userName != null) {
      claims.put("userName", userName);
    }
    if (nickname != null) {
      claims.put("nickname", nickname);
    }
    if (platform != null && !platform.isEmpty()) {
      claims.put("platform", platform);
    }
    JWTOptions options = new JWTOptions()
      .setAlgorithm(algorithm)
      .setExpiresInSeconds(tokenTtlSeconds);
    if (activeKid != null) {
      options.setHeader(new JsonObject().put("kid", activeKid));
    }
    return jwtAuth.generateToken(claims, options);
  }

  /** 解析 token header 中的 kid（base64 解码，不做签名校验） */
  public String getKid(String token) {
    JsonObject header = parseSegment(token, 0);
    return header != null ? header.getString("kid") : null;
  }

  /** 解析 token payload 中的 jti（base64 解码，不做签名校验） */
  public String getJti(String token) {
    JsonObject payload = parseSegment(token, 1);
    return payload != null ? payload.getString("jti") : null;
  }

  /** 解析 token payload 中的 exp（秒级 Unix 时间戳） */
  public long getExpiration(String token) {
    JsonObject payload = parseSegment(token, 1);
    return payload != null ? payload.getLong("exp", 0L) : 0L;
  }

  /** 解析 token payload 中的 iat（秒级 Unix 时间戳） */
  public long getIssuedAt(String token) {
    JsonObject payload = parseSegment(token, 1);
    return payload != null ? payload.getLong("iat", 0L) : 0L;
  }

  /** 解析 token payload 中的用户 id 字符串（优先 numeric id，回退 sub） */
  public String getUserId(String token) {
    JsonObject payload = parseSegment(token, 1);
    if (payload == null) {
      return null;
    }
    long id = payload.getLong("id", 0L);
    return id != 0 ? String.valueOf(id) : payload.getString("sub");
  }

  private JsonObject parseSegment(String token, int index) {
    try {
      String[] parts = token.split("\\.");
      if (parts.length <= index) {
        return null;
      }
      byte[] decoded = Base64.getUrlDecoder().decode(parts[index]);
      return new JsonObject(new String(decoded, StandardCharsets.UTF_8));
    } catch (Exception e) {
      return null;
    }
  }
}
