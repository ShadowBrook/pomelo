package com.github.moxib.pomelo.runtime;

import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.observability.OtelSetup;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import io.github.shadowbrook.RedisClusterManager;
import io.github.shadowbrook.config.RedisConfig;
import io.vertx.core.Vertx;
import io.vertx.core.VertxBuilder;
import io.vertx.core.VertxOptions;
import io.vertx.core.eventbus.EventBusOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.core.spi.VertxMetricsFactory;
import io.vertx.core.spi.VertxTracerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Vert.x 集群工具。
 * 通过 {@code vertx-redis-clustermanager} 实现 Redis 集群。
 *
 * <h3>配置方式</h3>
 * 遵循项目统一配置规范，优先级从低到高：
 * <ol>
 *   <li>{@code conf/config.yaml} 中的 {@code redis.cm.*} 默认值</li>
 *   <li>{@code POMELO_REDIS_CM_*} 环境变量覆盖</li>
 * </ol>
 *
 * <pre>
 *   # config.yaml
 *   redis:
 *     cm:
 *       endpoint: "redis://127.0.0.1:6379"
 *       keyNamespace: "pomelo"
 *       username: ""
 *       password: ""
 * </pre>
 *
 * 使用方式：
 * <pre>
 *   java -Dvertx.cluster=true -jar pomelo-gateway.jar
 *   POMELO_REDIS_CM_ENDPOINT=redis://redis-prod:6379 java -Dvertx.cluster=true -jar ...
 * </pre>
 */
public final class ClusterHelper {

  private static final Logger LOG = LoggerFactory.getLogger(ClusterHelper.class);

  private static final String YAML_PATH = "conf/config.yaml";

  // 最近一次集群模式创建的 CM 实例，供应用层做订阅可见性自检（2026-09-07 事故加固 P2/P5）
  private static volatile RedisClusterManager lastClusterManager;

  /**
   * 返回最近一次以集群模式创建的 {@link RedisClusterManager}；非集群模式或尚未创建时为空。
   */
  public static Optional<RedisClusterManager> clusterManager() {
    return Optional.ofNullable(lastClusterManager);
  }

  private ClusterHelper() {}

  /**
   * 创建 Vert.x 实例，自动检测集群模式。
   */
  public static Vertx createVertx() {
    return createVertx(new VertxOptions(), null);
  }

  /**
   * 创建 Vert.x 实例（自动检测集群模式），挂接自定义 metrics 工厂
   * （如 seqsvr 的 Prometheus registry）；不需要时传 null。
   */
  public static Vertx createVertx(VertxMetricsFactory metricsFactory) {
    return createVertx(new VertxOptions(), metricsFactory);
  }

  /**
   * 创建 Vert.x 实例（自动检测集群模式），调用方可注入自定义 VertxOptions 与
   * metrics 工厂；options 中的其余字段沿用默认值。
   */
  public static Vertx createVertx(VertxOptions options, VertxMetricsFactory metricsFactory) {
    // 优先原生传输：Linux 且 io_uring 依赖在 classpath 时走 io_uring，
    // macOS 开发机 / 内核过旧 / 容器 seccomp 拦截 io_uring 系统调用时由 Vert.x 自动回退 NIO；
    // -Dvertx.preferNativeTransport=false 为线上异常时的逃生开关（与 -Dvertx.cluster 同风格）
    options.setPreferNativeTransport(
        Boolean.parseBoolean(System.getProperty("vertx.preferNativeTransport", "true")));
    VertxBuilder builder = Vertx.builder()
        .with(options);
    if (metricsFactory != null) {
      builder = builder.withMetrics(metricsFactory);
    }
    VertxTracerFactory tracerFactory = OtelSetup.createIfEnabled();
    if (tracerFactory != null) {
      builder = builder.withTracer(tracerFactory);
    }

    if (!isClustered()) {
      LOG.info("Creating standalone (non-clustered) Vert.x instance");
      Vertx vertx = builder.build();
      if (metricsFactory != null) {
        PomeloMetrics.startEventLoopMonitor(vertx);
      }
      LOG.info("Standalone Vert.x started, nativeTransportEnabled={}",
          vertx.isNativeTransportEnabled());
      return vertx;
    }

    RedisConfig redisConfig = loadRedisConfig();
    RedisClusterManager clusterManager = new RedisClusterManager(redisConfig);
    LOG.info("Creating clustered Vert.x instance with Redis CM (endpoints: {})",
        redisConfig.getEndpoints());
    if (redisConfig.getKeyNamespace() != null && !redisConfig.getKeyNamespace().isEmpty()) {
      LOG.info("Redis CM key namespace: {}", redisConfig.getKeyNamespace());
    }

    EventBusOptions ebOptions = new EventBusOptions();
    String publicHost = ConfigHolder.getString("cluster.publicHost", "");
    if (publicHost != null && !publicHost.isBlank()) {
      ebOptions.setClusterPublicHost(publicHost.trim());
    }
    int publicPort = ConfigHolder.getInt("cluster.publicPort", 0);
    if (publicPort > 0) {
      ebOptions.setClusterPublicPort(publicPort);
    }
    if (ConfigHolder.getBoolean("cluster.tls.enabled", false)) {
      ebOptions.setSsl(true);
      String certPath = ConfigHolder.getString("cluster.tls.certPath", "");
      String keyPath = ConfigHolder.getString("cluster.tls.keyPath", "");
      if (certPath != null && !certPath.isBlank() && keyPath != null && !keyPath.isBlank()) {
        ebOptions.setKeyCertOptions(new PemKeyCertOptions().setCertPath(certPath.trim()).setKeyPath(keyPath.trim()));
      }
      String trustPath = ConfigHolder.getString("cluster.tls.trustPath", "");
      if (trustPath != null && !trustPath.isBlank()) {
        ebOptions.setTrustOptions(new PemTrustOptions().addCertPath(trustPath.trim()));
      }
      if (ConfigHolder.getBoolean("cluster.tls.trustAll", false)) {
        ebOptions.setTrustAll(true);
      }
      LOG.info("EventBus 集群内网 TLS 已启用");
    }
    options.setEventBusOptions(ebOptions);

    try {
      Vertx vertx = builder
          .withClusterManager(clusterManager)
          .buildClustered()
          .toCompletionStage()
          .toCompletableFuture()
          .get(60, TimeUnit.SECONDS);
      if (metricsFactory != null) {
        PomeloMetrics.startEventLoopMonitor(vertx);
      }
      LOG.info("Clustered Vert.x started, isClustered={}, nativeTransportEnabled={}",
          vertx.isClustered(), vertx.isNativeTransportEnabled());
      lastClusterManager = clusterManager;
      return vertx;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Interrupted while waiting for clustered Vert.x", e);
    } catch (ExecutionException | TimeoutException e) {
      throw new RuntimeException("Failed to create clustered Vert.x: " + e.getMessage(), e);
    }
  }

  /**
   * 加载 Redis 集群配置。
   * 先从 config.yaml 读取，再应用 POMELO_ 环境变量覆盖。
   */
  private static RedisConfig loadRedisConfig() {
    JsonObject yamlConfig = loadYamlConfig();

    // 从 YAML 读取 redis.cm 节点（ClusterManager 专用），不存在则用空对象
    JsonObject redisConfig = getNestedOrDefault(yamlConfig, "redis", new JsonObject());
    JsonObject cmConfig = getNestedOrDefault(redisConfig, "cm", new JsonObject());

    // 应用 POMELO_REDIS_CM_* 环境变量覆盖
    cmConfig = applyEnvOverrides(cmConfig, "POMELO_REDIS_CM_");

    return buildRedisConfig(cmConfig);
  }

  /**
   * 优先从工作目录 {@code conf/config.yaml} 加载（与 {@link ConfigHolder} 同源），
   * 不存在时再回退 classpath，避免两套配置加载路径发生漂移。
   */
  private static JsonObject loadYamlConfig() {
    Path localPath = Path.of(YAML_PATH);
    if (Files.isRegularFile(localPath)) {
      try (InputStream in = Files.newInputStream(localPath)) {
        return parseYaml(in);
      } catch (IOException e) {
        LOG.warn("Failed to load local {}: {}, falling back to classpath", YAML_PATH, e.getMessage());
      }
    }
    try (InputStream in = ClusterHelper.class.getClassLoader().getResourceAsStream(YAML_PATH)) {
      if (in == null) {
        LOG.warn("config.yaml not found on filesystem or classpath, using defaults");
        return new JsonObject();
      }
      return parseYaml(in);
    } catch (Exception e) {
      LOG.warn("Failed to load config.yaml: {}, using defaults", e.getMessage());
      return new JsonObject();
    }
  }

  private static JsonObject parseYaml(InputStream in) {
    Yaml yaml = new Yaml();
    Map<String, Object> map = yaml.load(in);
    if (map == null) {
      return new JsonObject();
    }
    return new JsonObject(map);
  }

  /**
   * 按点分隔路径获取嵌套 JsonObject，不存在时返回默认值。
   */
  private static JsonObject getNestedOrDefault(JsonObject root, String path, JsonObject defaultValue) {
    String[] parts = path.split("\\.");
    JsonObject current = root;
    for (int i = 0; i < parts.length; i++) {
      if (current == null) {
        return defaultValue;
      }
      if (i == parts.length - 1) {
        JsonObject result = current.getJsonObject(parts[i]);
        return result != null ? result : defaultValue;
      }
      current = current.getJsonObject(parts[i]);
    }
    return defaultValue;
  }

  /**
   * 将环境变量中指定前缀的值覆盖到配置对象中。
   * POMELO_REDIS_CM_ADDRESS → address
   * POMELO_REDIS_CM_KEY_NAMESPACE → keyNamespace
   */
  private static JsonObject applyEnvOverrides(JsonObject base, String prefix) {
    JsonObject result = base.copy();
    System.getenv().forEach((key, value) -> {
      if (key.startsWith(prefix)) {
        String fieldName = key.substring(prefix.length())
            .toLowerCase();
        // 将下划线转为驼峰命名，匹配 config.yaml 中的字段名
        // POMELO_REDIS_CLUSTER_KEY_NAMESPACE → keyNamespace
        String camel = toCamelCase(fieldName);
        result.put(camel, value);
        LOG.debug("Env override: {} -> {} = {}", key, camel, ConfigHolder.redactIfSensitive(camel, value));
      }
    });
    return result;
  }

  /**
   * 下划线分隔转驼峰：key_namespace → keyNamespace
   */
  private static String toCamelCase(String snakeCase) {
    StringBuilder sb = new StringBuilder();
    boolean upperNext = false;
    for (char c : snakeCase.toCharArray()) {
      if (c == '_') {
        upperNext = true;
      } else if (upperNext) {
        sb.append(Character.toUpperCase(c));
        upperNext = false;
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  /**
   * 从配置对象构建 RedisConfig。
   */
  private static RedisConfig buildRedisConfig(JsonObject cm) {
    RedisConfig config = new RedisConfig();

    String endpoint = cm.getString("endpoint");
    if (endpoint != null && !endpoint.isBlank()) {
      for (String part : endpoint.split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          config.addEndpoint(trimmed);
        }
      }
    }

    String keyNamespace = cm.getString("keyNamespace");
    if (keyNamespace != null && !keyNamespace.isBlank()) {
      config.setKeyNamespace(keyNamespace);
    }

    String username = cm.getString("username");
    if (username != null && !username.isBlank()) {
      config.setUsername(username);
    }

    String password = cm.getString("password");
    if (password != null && !password.isBlank()) {
      config.setPassword(password);
    }

    return config;
  }

  /**
   * 是否启用集群模式。
   */
  public static boolean isClustered() {
    return Boolean.getBoolean("vertx.cluster") || "true".equals(System.getenv("VERTX_CLUSTER"));
  }

  /**
   * 非集群模式下告警：session 路由依赖集群 EventBus，
   * 非集群时 SessionRouteTable 会静默 no-op（推送退化为本进程点对点投递，跨进程不可达），
   * 多实例部署必须加 -Dvertx.cluster=true。
   */
  public static void warnIfNotClustered(Vertx vertx, String role) {
    if (vertx != null && !vertx.isClustered()) {
      LOG.warn("{} 以非集群模式启动：session 路由与跨进程 push 将退化（单进程本地投递 / 跨进程不可达），" +
        "多实例部署请加 -Dvertx.cluster=true", role);
    }
  }
}
