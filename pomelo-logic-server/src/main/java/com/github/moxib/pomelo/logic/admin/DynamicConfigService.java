package com.github.moxib.pomelo.logic.admin;

import com.github.moxib.pomelo.logic.ai.AiConfig;
import com.github.moxib.pomelo.logic.ai.StreamConfig;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.logic.media.MinioObjectPresigner;
import com.github.moxib.pomelo.logic.media.ObjectPresigner;
import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;

import java.net.InetAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 管理端动态配置服务（AI Token 与 OSS 服务地址）。
 * <p>
 * 负责读取/持久化 {@code im_system_config}、脱敏返回管理端视图、验证 OSS 连通性，
 * 并通过 Vert.x EventBus {@value #RELOAD_EVENT_ADDRESS} 广播给同节点各 Verticle 与集群节点。
 */
public class DynamicConfigService {

  public static final String RELOAD_EVENT_ADDRESS = "admin.config.reloaded";
  public static final String SCOPE_AI = "ai";
  public static final String SCOPE_OSS = "oss";

  private static final Set<String> ALLOWED_AI_FORMATS = Set.of("echo", "openai", "anthropic");
  private static final Set<String> SECRET_KEYS = Set.of("ai.apiKey", "media.secretKey");
  private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
    "metadata.google.internal",
    "metadata.goog",
    "metadata"
  );

  private final Vertx vertx;
  private final SystemConfigRepository repo;
  private final ConfigSecretCipher cipher;
  private final ConcurrentHashMap<String, String> overrides = new ConcurrentHashMap<>();

  public DynamicConfigService(Vertx vertx, SystemConfigRepository repo) {
    this(vertx, repo, ConfigSecretCipher.fromConfig());
  }

  public DynamicConfigService(Vertx vertx, SystemConfigRepository repo, ConfigSecretCipher cipher) {
    this.vertx = vertx;
    this.repo = repo;
    this.cipher = cipher != null ? cipher : ConfigSecretCipher.fromConfig();
  }

  /** 启动或收到 EventBus 广播后从数据库刷新全量覆盖配置（敏感字段自动解密到内存） */
  public Future<Map<String, String>> reloadFromDb() {
    return repo.loadAll().map(loaded -> {
      overrides.clear();
      if (loaded != null) {
        loaded.forEach((k, v) -> overrides.put(k, SECRET_KEYS.contains(k) ? cipher.decrypt(v) : v));
      }
      return Map.copyOf(overrides);
    });
  }

  public Map<String, String> snapshot() {
    return Map.copyOf(overrides);
  }

  /** 判断用户是否命中 admin.userIds 白名单 */
  public static boolean isAdmin(long userId) {
    return isAdmin(userId, ConfigHolder.getString("admin.userIds", ""));
  }

  static boolean isAdmin(long userId, String raw) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    String target = String.valueOf(userId);
    return Arrays.stream(raw.split(","))
      .map(String::trim)
      .anyMatch(target::equals);
  }

  public AiConfig effectiveAiConfig() {
    return AiConfig.fromConfig(overrides);
  }

  public StreamConfig effectiveStreamConfig() {
    return StreamConfig.fromConfig(overrides);
  }

  public ObjectPresigner buildPresigner() {
    return new MinioObjectPresigner(
      str("media.endpoint", "http://silo:9000"),
      str("media.publicEndpoint", ""),
      str("media.bucket", "pomelo-media"),
      str("media.accessKey", "pomelo-admin"),
      str("media.secretKey", "pomelo-admin-password"),
      integer("media.putUrlTtlSeconds", 300),
      integer("media.getUrlTtlSeconds", 604800)
    );
  }

  /** 管理端读取配置（密钥字段脱敏，不回显明文） */
  public JsonObject getAdminView() {
    AiConfig ai = effectiveAiConfig();
    String apiKey = ai.apiKey();
    String secretKey = str("media.secretKey", "");
    return new JsonObject()
      .put("ai", new JsonObject()
        .put("format", ai.format())
        .put("baseUrl", ai.baseUrl())
        .put("apiKeyMasked", maskSecret(apiKey))
        .put("hasApiKey", apiKey != null && !apiKey.isBlank())
        .put("model", ai.model())
        .put("maxTokens", ai.maxTokens())
        .put("systemPrompt", ai.systemPrompt())
        .put("serverFallback", ai.serverFallback())
        .put("botUserIds", str("stream.botUserIds", "")))
      .put("oss", new JsonObject()
        .put("endpoint", str("media.endpoint", "http://silo:9000"))
        .put("publicEndpoint", str("media.publicEndpoint", ""))
        .put("bucket", str("media.bucket", "pomelo-media"))
        .put("accessKey", str("media.accessKey", "pomelo-admin"))
        .put("secretKeyMasked", maskSecret(secretKey))
        .put("hasSecretKey", secretKey != null && !secretKey.isBlank())
        .put("putUrlTtlSeconds", integer("media.putUrlTtlSeconds", 300))
        .put("getUrlTtlSeconds", integer("media.getUrlTtlSeconds", 604800)));
  }

  /** 供 pomelo-ai 独立进程同步的运行时 AI 配置 */
  public JsonObject getBotRuntimeView() {
    AiConfig ai = effectiveAiConfig();
    return new JsonObject()
      .put("format", ai.format())
      .put("baseUrl", ai.baseUrl())
      .put("apiKey", ai.apiKey())
      .put("model", ai.model())
      .put("maxTokens", ai.maxTokens())
      .put("anthropicVersion", ai.anthropicVersion())
      .put("systemPrompt", ai.systemPrompt());
  }

  /** 更新 AI 配置并广播 EventBus 刷新事件 */
  public Future<JsonObject> updateAiConfig(JsonObject body, long operatorId) {
    if (body == null) {
      return Future.failedFuture(new IllegalArgumentException("请求体不能为空"));
    }
    String format = trimToEmpty(body.getString("format"));
    if (!ALLOWED_AI_FORMATS.contains(format)) {
      return Future.failedFuture(new IllegalArgumentException("ai.format 仅支持 echo / openai / anthropic"));
    }
    String baseUrl = trimToEmpty(body.getString("baseUrl"));
    if (!"echo".equals(format) && !isValidHttpUrl(baseUrl)) {
      return Future.failedFuture(new IllegalArgumentException("baseUrl 必须是合法的 http/https 地址"));
    }
    String model = trimToEmpty(body.getString("model"));
    if (!"echo".equals(format) && model.isEmpty()) {
      return Future.failedFuture(new IllegalArgumentException("model 不能为空"));
    }
    int maxTokens = body.getInteger("maxTokens", effectiveAiConfig().maxTokens());
    if (maxTokens <= 0 || maxTokens > 2_000_000) {
      return Future.failedFuture(new IllegalArgumentException("maxTokens 必须在 1..2000000 之间"));
    }

    Map<String, String> entries = new HashMap<>();
    entries.put("ai.format", format);
    entries.put("ai.baseUrl", baseUrl);
    entries.put("ai.model", model);
    entries.put("ai.maxTokens", String.valueOf(maxTokens));
    if (body.containsKey("systemPrompt") && body.getString("systemPrompt") != null) {
      entries.put("ai.systemPrompt", body.getString("systemPrompt").trim());
    }
    if (body.containsKey("serverFallback") && body.getValue("serverFallback") instanceof Boolean fallback) {
      entries.put("ai.serverFallback", String.valueOf(fallback));
    }
    if (body.containsKey("botUserIds") && body.getString("botUserIds") != null) {
      entries.put("stream.botUserIds", normalizeBotUserIds(body.getString("botUserIds")));
    }
    String apiKey = body.getString("apiKey");
    if (apiKey != null && !apiKey.isBlank()) {
      entries.put("ai.apiKey", apiKey.trim());
    }

    return repo.upsertAll(encryptForStorage(entries), operatorId).map(v -> {
      overrides.putAll(entries);
      publishReload(SCOPE_AI);
      return getAdminView();
    });
  }

  /** 更新 OSS 配置并广播 EventBus 刷新事件 */
  public Future<JsonObject> updateOssConfig(JsonObject body, long operatorId) {
    if (body == null) {
      return Future.failedFuture(new IllegalArgumentException("请求体不能为空"));
    }
    String endpoint = trimToEmpty(body.getString("endpoint"));
    String publicEndpoint = trimToEmpty(body.getString("publicEndpoint"));
    String bucket = trimToEmpty(body.getString("bucket"));
    String accessKey = trimToEmpty(body.getString("accessKey"));
    if (!isValidHttpUrl(endpoint) || isBlockedMetadataEndpoint(endpoint)) {
      return Future.failedFuture(new IllegalArgumentException("endpoint 必须是合法且安全的 http/https 地址"));
    }
    if (!publicEndpoint.isEmpty() && !isValidHttpUrl(publicEndpoint)) {
      return Future.failedFuture(new IllegalArgumentException("publicEndpoint 必须是合法的 http/https 地址"));
    }
    if (bucket.isEmpty() || accessKey.isEmpty()) {
      return Future.failedFuture(new IllegalArgumentException("bucket 与 accessKey 不能为空"));
    }
    int putTtl = body.getInteger("putUrlTtlSeconds", integer("media.putUrlTtlSeconds", 300));
    int getTtl = body.getInteger("getUrlTtlSeconds", integer("media.getUrlTtlSeconds", 604800));
    if (putTtl <= 0 || putTtl > 604800 || getTtl <= 0 || getTtl > 604800) {
      return Future.failedFuture(new IllegalArgumentException("签名有效期必须在 1..604800 秒之间"));
    }

    Map<String, String> entries = new HashMap<>();
    entries.put("media.endpoint", endpoint);
    entries.put("media.publicEndpoint", publicEndpoint);
    entries.put("media.bucket", bucket);
    entries.put("media.accessKey", accessKey);
    entries.put("media.putUrlTtlSeconds", String.valueOf(putTtl));
    entries.put("media.getUrlTtlSeconds", String.valueOf(getTtl));
    String secretKey = body.getString("secretKey");
    if (secretKey != null && !secretKey.isBlank()) {
      entries.put("media.secretKey", secretKey.trim());
    }

    return repo.upsertAll(encryptForStorage(entries), operatorId).map(v -> {
      overrides.putAll(entries);
      publishReload(SCOPE_OSS);
      return getAdminView();
    });
  }

  /** 使用请求参数临时构建 MinioClient 探测 bucketExists（不落库） */
  public Future<JsonObject> testOssConnection(JsonObject body) {
    if (body == null) {
      return Future.failedFuture(new IllegalArgumentException("请求体不能为空"));
    }
    String endpoint = trimToEmpty(body.getString("endpoint"));
    String bucket = trimToEmpty(body.getString("bucket"));
    String accessKey = trimToEmpty(body.getString("accessKey"));
    String rawSecret = body.getString("secretKey");
    String secretKey = (rawSecret == null || rawSecret.isBlank())
      ? str("media.secretKey", "") : rawSecret.trim();

    if (!isValidHttpUrl(endpoint) || isBlockedMetadataEndpoint(endpoint)) {
      return Future.failedFuture(new IllegalArgumentException("endpoint 必须是合法且安全的 http/https 地址"));
    }
    if (bucket.isEmpty() || accessKey.isEmpty() || secretKey.isEmpty()) {
      return Future.failedFuture(new IllegalArgumentException("bucket、accessKey、secretKey 不能为空"));
    }

    return vertx.executeBlocking(() -> {
      long start = System.currentTimeMillis();
      MinioClient client = MinioClient.builder()
        .endpoint(endpoint)
        .region("us-east-1")
        .credentials(accessKey, secretKey)
        .build();
      boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
      long latencyMs = System.currentTimeMillis() - start;
      return new JsonObject()
        .put("ok", true)
        .put("bucketExists", exists)
        .put("latencyMs", latencyMs);
    });
  }

  private Map<String, String> encryptForStorage(Map<String, String> plainEntries) {
    Map<String, String> stored = new HashMap<>(plainEntries.size());
    plainEntries.forEach((k, v) -> stored.put(k, SECRET_KEYS.contains(k) ? cipher.encrypt(v) : v));
    return stored;
  }

  /** 拦截云厂商元数据与链路本地地址（防 SSRF 窃取实例凭证）；允许内网 Docker/K8s 私网地址 */
  static boolean isBlockedMetadataEndpoint(String raw) {
    if (Boolean.parseBoolean(ConfigHolder.getString("admin.allowMetadataEndpoint", "false"))) {
      return false;
    }
    try {
      String host = URI.create(raw).getHost();
      if (host == null || host.isBlank()) {
        return true;
      }
      String lower = host.toLowerCase(Locale.ROOT);
      if (BLOCKED_METADATA_HOSTS.contains(lower) || lower.endsWith(".metadata.google.internal")) {
        return true;
      }
      InetAddress addr = InetAddress.getByName(host);
      return addr.isLinkLocalAddress() || addr.isMulticastAddress();
    } catch (Exception e) {
      return false;
    }
  }

  private void publishReload(String scope) {
    vertx.eventBus().publish(RELOAD_EVENT_ADDRESS, new JsonObject().put("scope", scope));
  }

  private String str(String key, String def) {
    String v = overrides.get(key);
    return v != null ? v : ConfigHolder.getString(key, def);
  }

  private int integer(String key, int def) {
    String v = overrides.get(key);
    if (v != null) {
      try {
        return Integer.parseInt(v.trim());
      } catch (Exception ignored) {
        return def;
      }
    }
    return ConfigHolder.getInt(key, def);
  }

  static String maskSecret(String value) {
    if (value == null || value.isBlank()) {
      return "";
    }
    String trimmed = value.trim();
    if (trimmed.length() <= 4) {
      return "****";
    }
    return "****" + trimmed.substring(trimmed.length() - 4);
  }

  private static String normalizeBotUserIds(String raw) {
    return Arrays.stream(raw.split(","))
      .map(String::trim)
      .filter(s -> !s.isEmpty())
      .map(s -> {
        try {
          return String.valueOf(Long.parseLong(s));
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("botUserIds 包含非法数字 ID: " + s);
        }
      })
      .collect(Collectors.joining(","));
  }

  private static boolean isValidHttpUrl(String raw) {
    if (raw == null || raw.isEmpty()) {
      return false;
    }
    try {
      URI uri = URI.create(raw);
      String scheme = uri.getScheme();
      return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
        && uri.getHost() != null && !uri.getHost().isBlank();
    } catch (Exception e) {
      return false;
    }
  }

  private static String trimToEmpty(String s) {
    return Objects.requireNonNullElse(s, "").trim();
  }
}
