package com.github.moxib.pomelo.logic;

import com.github.moxib.pomelo.runtime.ClusterHelper;
import com.github.moxib.pomelo.runtime.GracefulShutdown;
import com.github.moxib.pomelo.config.ConfigHolder;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.id.WorkerIdResolver;
import com.github.moxib.pomelo.logic.shared.PgPoolFactory;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.mq.MqConfig;
import com.github.moxib.pomelo.mq.MqTransport;
import com.github.moxib.pomelo.mq.MqTransportFactory;
import com.github.moxib.pomelo.routing.PushCodec;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Logic-Server 启动入口。
 *
 * 本地模式（默认）：
 *   java -jar pomelo-logic-server.jar
 *
 * 集群模式：
 *   java -Dvertx.cluster=true -jar pomelo-logic-server.jar
 */
public class LogicMain extends VerticleBase {

  private static final Logger LOG = LoggerFactory.getLogger(LogicMain.class);

  private MqTransport mqTransport;

  @Override
  public Future<?> start() {
    ClusterHelper.warnIfNotClustered(vertx, "Logic-Server");
    return ConfigHolder.load(vertx)
      .compose(v -> RedisFactory.get(vertx).connect())
      .compose(v -> startMq())
      .compose(mqConfig -> WorkerIdResolver.resolve(vertx)
        .compose(workerId -> {
          SnowflakeIdGenerator snowflake = new SnowflakeIdGenerator(workerId);
          int logicInstances = resolveInstances(ConfigHolder.getInt("logic.instances", 1));
          int apiInstances = resolveInstances(ConfigHolder.getInt("api.http.instances", 1));
          LOG.info("workerId 已解析: {}, 部署实例数 logic={} api={} mq={}",
            workerId, logicInstances, apiInstances, mqTransport.type());
          String topic = mqConfig.groupPushTopic();
          return Future.all(
            vertx.deployVerticle(() -> new LogicVerticle(snowflake, mqTransport, topic),
              new DeploymentOptions().setInstances(logicInstances)),
            vertx.deployVerticle(() -> new ApiVerticle(snowflake),
              new DeploymentOptions().setInstances(apiInstances))
          );
        }))
      .mapEmpty();
  }

  private Future<MqConfig> startMq() {
    MqConfig mqConfig = MqConfig.fromConfig();
    this.mqTransport = MqTransportFactory.create(vertx, mqConfig);
    return mqTransport.start().compose(v -> {
      if (mqTransport.type() == MqConfig.MqType.ROCKETMQ
        && mqConfig.groupPushTopic() != null
        && !mqConfig.groupPushTopic().isBlank()) {
        PushRouter consumerRouter = new PushRouter(vertx);
        return mqTransport.subscribe(mqConfig.groupPushTopic(), "c2g", msg -> {
          PushCodec.BatchPush task = PushCodec.decodeBatch(Buffer.buffer(msg.body()));
          List<String> userIds = task.targets().stream().map(PushCodec.Target::userId).toList();
          return consumerRouter.deliverBatchNow(userIds, task.cmd(), task.body());
        }).map(mqConfig);
      }
      return Future.succeededFuture(mqConfig);
    });
  }

  @Override
  public Future<?> stop() {
    Future<Void> closeMq = mqTransport != null ? mqTransport.close() : Future.succeededFuture();
    // 共享连接池由主入口统一关闭，避免多实例 LogicVerticle 先停的实例提前关闭仍在使用的池
    return closeMq.onComplete(ar -> {
      PgPoolFactory.close();
      RedisFactory redis = RedisFactory.current();
      if (redis != null) {
        redis.close();
      }
    });
  }

  private static int resolveInstances(int configured) {
    return configured <= 0 ? Runtime.getRuntime().availableProcessors() : configured;
  }

  public static void main(String[] args) {
    Vertx vertx = ClusterHelper.createVertx(PomeloMetrics.vertxMetricsFactory());
    vertx.deployVerticle(new LogicMain())
      .onSuccess(id -> {
        GracefulShutdown.register(vertx, "Logic-Server");
        LOG.info("Logic-Server started: deploymentId={}, clustered={}", id, vertx.isClustered());
      })
      .onFailure(e -> {
        // 启动失败必须退出：否则进程残留为"半启动节点"，既不服务也不释放资源
        LOG.error("Logic-Server startup failed", e);
        vertx.close().onComplete(ar -> System.exit(1));
      });
  }
}
