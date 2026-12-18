package com.github.moxib.pomelo.logic.shared;

import com.github.moxib.pomelo.config.ConfigHolder;
import io.vertx.core.Vertx;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.PemTrustOptions;
import io.vertx.pgclient.PgBuilder;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.SslMode;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PostgreSQL 连接池工厂（单例，支持可选只读副本读写分离）。
 * <p>
 * {@link #get(Vertx)} 返回主库连接池；{@link #read(Vertx)} 在配置了
 * {@code database.read.host}（非空）时返回只读副本连接池，未配置时自动回退主库连接池。
 */
public final class PgPoolFactory {

  private static final Logger LOG = LoggerFactory.getLogger(PgPoolFactory.class);

  private static volatile Pool primaryInstance;
  private static volatile Pool readInstance;

  private PgPoolFactory() {}

  /** 获取主库共享连接池，首次调用时创建 */
  public static Pool get(Vertx vertx) {
    if (primaryInstance == null) {
      synchronized (PgPoolFactory.class) {
        if (primaryInstance == null) {
          primaryInstance = buildPool(vertx, "database", "primary",
            ConfigHolder.getString("database.host", "localhost"));
        }
      }
    }
    return primaryInstance;
  }

  /**
   * 获取只读副本连接池（适用于历史消息拉取、昵称批量查询等可容忍极短复制延迟的读路径）。
   * 未配置 {@code database.read.host} 时直接返回主库连接池。
   */
  public static Pool read(Vertx vertx) {
    String readHost = ConfigHolder.getString("database.read.host", "");
    if (readHost == null || readHost.isBlank()) {
      return get(vertx);
    }
    if (readInstance == null) {
      synchronized (PgPoolFactory.class) {
        if (readInstance == null) {
          readInstance = buildPool(vertx, "database.read", "read-replica", readHost.trim());
        }
      }
    }
    return readInstance;
  }

  private static Pool buildPool(Vertx vertx, String prefix, String role, String host) {
    PgConnectOptions opts = new PgConnectOptions()
      .setHost(host)
      .setPort(ConfigHolder.getInt(prefix + ".port", ConfigHolder.getInt("database.port", 5432)))
      .setDatabase(ConfigHolder.getString(prefix + ".database", ConfigHolder.getString("database.database", "pomelo_db")))
      .setUser(ConfigHolder.getString(prefix + ".user", ConfigHolder.getString("database.user", "pomelo")))
      .setPassword(ConfigHolder.getString(prefix + ".password", ConfigHolder.getString("database.password", "pomelo123")));
    if (ConfigHolder.getBoolean(prefix + ".ssl.enabled", ConfigHolder.getBoolean("database.ssl.enabled", false))) {
      String mode = ConfigHolder.getString(prefix + ".ssl.mode", ConfigHolder.getString("database.ssl.mode", "VERIFY_CA"));
      opts.setSslMode(SslMode.of(mode.trim()));
      ClientSSLOptions sslOptions = new ClientSSLOptions();
      String trustPath = ConfigHolder.getString(prefix + ".ssl.trustPath", ConfigHolder.getString("database.ssl.trustPath", ""));
      if (trustPath != null && !trustPath.isBlank()) {
        sslOptions.setTrustOptions(new PemTrustOptions().addCertPath(trustPath.trim()));
      }
      if (ConfigHolder.getBoolean(prefix + ".ssl.trustAll", ConfigHolder.getBoolean("database.ssl.trustAll", false))) {
        sslOptions.setTrustAll(true);
      }
      opts.setSslOptions(sslOptions);
    }
    PoolOptions poolOptions = new PoolOptions()
      .setMaxSize(ConfigHolder.getInt(prefix + ".pool.maxSize", ConfigHolder.getInt("database.pool.maxSize", 10)))
      .setMaxWaitQueueSize(ConfigHolder.getInt(prefix + ".pool.maxWaitQueueSize", ConfigHolder.getInt("database.pool.maxWaitQueueSize", 50)))
      .setConnectionTimeout(ConfigHolder.getInt(prefix + ".pool.connectionTimeout", ConfigHolder.getInt("database.pool.connectionTimeout", 10000)))
      .setIdleTimeout(ConfigHolder.getInt(prefix + ".pool.idleTimeout", ConfigHolder.getInt("database.pool.idleTimeout", 60)));
    Pool pool = PgBuilder.pool().with(poolOptions).connectingTo(opts).using(vertx).build();
    LOG.info("PgPool({}) 已创建: {}:{}/{} (maxSize={})", role, opts.getHost(), opts.getPort(), opts.getDatabase(), poolOptions.getMaxSize());
    return pool;
  }

  /** 关闭主库与只读副本连接池（应用停机时调用） */
  public static void close() {
    synchronized (PgPoolFactory.class) {
      if (readInstance != null && readInstance != primaryInstance) {
        readInstance.close().onSuccess(v -> LOG.info("PgPool(read-replica) 已关闭"));
      }
      readInstance = null;
      if (primaryInstance != null) {
        primaryInstance.close().onSuccess(v -> LOG.info("PgPool(primary) 已关闭"));
        primaryInstance = null;
      }
    }
  }
}
