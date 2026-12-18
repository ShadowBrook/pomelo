package com.github.moxib.pomelo.mq;

import com.github.moxib.pomelo.metrics.PomeloMetrics;
import com.github.moxib.pomelo.resilience.VertxCircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientConfigurationBuilder;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.StaticSessionCredentialsProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.SimpleConsumer;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageBuilder;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.ProducerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * 基于 RocketMQ 5.x 官方 gRPC 客户端的全异步 Vert.x 适配器。
 * <p>
 * <ul>
 *   <li>启动与关闭在 {@link Vertx#executeBlocking} 中执行，避免阻塞 EventLoop；</li>
 *   <li>发送使用 {@code producer.sendAsync} + {@link ContextInternal#promise()}，回调严格切回调用方 EventLoop，
 *       并复用 {@link VertxCircuitBreaker} 熔断保护；</li>
 *   <li>消费使用 {@link SimpleConsumer} 的 {@code receiveAsync}/{@code ackAsync} 递归拉取闭环，
 *       本批异步处理完成后再发起下一轮拉取，零阻塞线程且具备天然背压。</li>
 * </ul>
 */
public final class RocketMqTransport implements MqTransport {

  private static final Logger LOG = LoggerFactory.getLogger(RocketMqTransport.class);

  private static final CircuitBreakerRegistry CB_REGISTRY = CircuitBreakerRegistry.of(
    CircuitBreakerConfig.custom()
      .failureRateThreshold(50)
      .slowCallRateThreshold(80)
      .slowCallDurationThreshold(Duration.ofSeconds(2))
      .slidingWindowSize(20)
      .minimumNumberOfCalls(10)
      .waitDurationInOpenState(Duration.ofSeconds(15))
      .permittedNumberOfCallsInHalfOpenState(3)
      .build()
  );

  static {
    VertxCircuitBreaker.bindMetrics(CB_REGISTRY);
  }

  private final Vertx vertx;
  private final MqConfig config;
  private final CircuitBreaker circuitBreaker;
  private final AtomicBoolean stopped = new AtomicBoolean(false);
  private final List<SimpleConsumer> consumers = new CopyOnWriteArrayList<>();

  private volatile ClientServiceProvider provider;
  private volatile Producer producer;

  public RocketMqTransport(Vertx vertx, MqConfig config) {
    this.vertx = vertx;
    this.config = config;
    this.circuitBreaker = CB_REGISTRY.circuitBreaker("rocketmq-producer");
  }

  @Override
  public MqConfig.MqType type() {
    return MqConfig.MqType.ROCKETMQ;
  }

  @Override
  public Future<Void> start() {
    return vertx.executeBlocking(() -> {
      ClientServiceProvider loaded = ClientServiceProvider.loadService();
      ClientConfiguration clientConfig = buildClientConfig();
      ProducerBuilder builder = loaded.newProducerBuilder()
        .setClientConfiguration(clientConfig)
        .setMaxAttempts(Math.max(1, config.maxAttempts()));
      if (config.groupPushTopic() != null && !config.groupPushTopic().isBlank()) {
        builder.setTopics(config.groupPushTopic());
      }
      Producer created = builder.build();
      this.provider = loaded;
      this.producer = created;
      LOG.info("RocketMQ 5.x Producer 已启动: endpoints={} topic={}",
        config.endpoints(), config.groupPushTopic());
      return null;
    });
  }

  @Override
  public Future<Void> publish(MqMessage mqMessage) {
    Producer currentProducer = this.producer;
    ClientServiceProvider currentProvider = this.provider;
    if (currentProducer == null || currentProvider == null || stopped.get()) {
      return Future.failedFuture("RocketMQ Producer 未启动或已关闭");
    }
    return VertxCircuitBreaker.executeFuture(circuitBreaker, () -> {
      ContextInternal ctx = ContextInternal.current();
      Promise<Void> promise = ctx != null ? ctx.promise() : Promise.promise();
      try {
        MessageBuilder builder = currentProvider.newMessageBuilder()
          .setTopic(mqMessage.topic())
          .setBody(mqMessage.body() != null ? mqMessage.body() : new byte[0]);
        if (mqMessage.tag() != null && !mqMessage.tag().isEmpty()) {
          builder.setTag(mqMessage.tag());
        }
        if (mqMessage.key() != null && !mqMessage.key().isEmpty()) {
          builder.setKeys(mqMessage.key());
        }
        if (mqMessage.properties() != null) {
          mqMessage.properties().forEach(builder::addProperty);
        }
        if (mqMessage.deliveryTimestampMs() != null) {
          builder.setDeliveryTimestamp(mqMessage.deliveryTimestampMs());
        }
        Message built = builder.build();
        currentProducer.sendAsync(built).whenComplete((receipt, err) -> {
          if (err != null) {
            PomeloMetrics.counter("im.mq.publish.total", "type", "rocketmq", "result", "fail").increment();
            Throwable cause = err instanceof CompletionException && err.getCause() != null
              ? err.getCause() : err;
            promise.fail(cause);
          } else {
            PomeloMetrics.counter("im.mq.publish.total", "type", "rocketmq", "result", "ok").increment();
            promise.complete();
          }
        });
      } catch (Exception e) {
        promise.fail(e);
      }
      return promise.future();
    });
  }

  @Override
  public Future<Void> subscribe(String topic, String tagExpression, Function<MqMessage, Future<Void>> handler) {
    Context pollContext = vertx.getOrCreateContext();
    String expr = (tagExpression == null || tagExpression.isBlank()) ? "*" : tagExpression.trim();
    return vertx.executeBlocking(() -> {
      ClientServiceProvider loaded = this.provider != null ? this.provider : ClientServiceProvider.loadService();
      FilterExpression filter = new FilterExpression(expr, FilterExpressionType.TAG);
      SimpleConsumer consumer = loaded.newSimpleConsumerBuilder()
        .setClientConfiguration(buildClientConfig())
        .setConsumerGroup(config.consumerGroup())
        .setAwaitDuration(Duration.ofSeconds(Math.max(1, config.awaitDurationSec())))
        .setSubscriptionExpressions(Map.of(topic, filter))
        .build();
      consumers.add(consumer);
      LOG.info("RocketMQ 5.x SimpleConsumer 已订阅: topic={} tag={} group={}",
        topic, expr, config.consumerGroup());
      return consumer;
    }).onSuccess(consumer -> pollContext.runOnContext(v -> pollLoop(consumer, pollContext, topic, handler)))
      .mapEmpty();
  }

  private void pollLoop(SimpleConsumer consumer, Context ctx, String topic,
                        Function<MqMessage, Future<Void>> handler) {
    if (stopped.get()) {
      return;
    }
    int batchSize = Math.max(1, config.pollBatchSize());
    // RocketMQ 5.x Proxy 硬性要求 invisibleTime >= 10000ms
    Duration invisible = Duration.ofSeconds(Math.max(10, config.invisibleDurationSec()));
    consumer.receiveAsync(batchSize, invisible).whenComplete((views, err) ->
      ctx.runOnContext(v -> {
        if (stopped.get()) {
          return;
        }
        if (err != null) {
          LOG.warn("RocketMQ 拉取失败 topic={}: {}", topic, err.getMessage());
          vertx.setTimer(1_000L, id -> pollLoop(consumer, ctx, topic, handler));
          return;
        }
        if (views == null || views.isEmpty()) {
          pollLoop(consumer, ctx, topic, handler);
          return;
        }
        List<Future<Void>> tasks = new ArrayList<>(views.size());
        for (MessageView view : views) {
          MqMessage msg = toMqMessage(view);
          Future<Void> handled;
          try {
            handled = handler.apply(msg);
          } catch (Exception e) {
            handled = Future.failedFuture(e);
          }
          Future<Void> task = handled
            .compose(ok -> ackAsync(consumer, view, ctx))
            .onSuccess(ok -> PomeloMetrics.counter("im.mq.consume.total", "type", "rocketmq", "result", "ok").increment())
            .recover(e -> {
              // 处理失败不 ack，交由 RocketMQ 在不可见时间到期后自动重试或入死信队列
              PomeloMetrics.counter("im.mq.consume.total", "type", "rocketmq", "result", "fail").increment();
              LOG.warn("RocketMQ 消费失败（未 ack，将重试） topic={} msgId={}: {}",
                topic, view.getMessageId(), e.getMessage());
              return Future.succeededFuture();
            });
          tasks.add(task);
        }
        // 本批全部处理完成后再拉取下一批，形成天然背压
        Future.all(tasks).onComplete(ar -> pollLoop(consumer, ctx, topic, handler));
      })
    );
  }

  private static Future<Void> ackAsync(SimpleConsumer consumer, MessageView view, Context ctx) {
    Promise<Void> promise = Promise.promise();
    consumer.ackAsync(view).whenComplete((v, err) -> ctx.runOnContext(ignored -> {
      if (err != null) {
        promise.fail(err);
      } else {
        promise.complete();
      }
    }));
    return promise.future();
  }

  private static MqMessage toMqMessage(MessageView view) {
    ByteBuffer bodyBuf = view.getBody();
    byte[] bytes = new byte[bodyBuf.remaining()];
    bodyBuf.get(bytes);
    String tag = view.getTag().orElse("");
    String key = view.getKeys().stream().findFirst().orElse("");
    Long deliveryAt = view.getDeliveryTimestamp().orElse(null);
    return new MqMessage(view.getTopic(), tag, key, bytes, view.getProperties(), deliveryAt);
  }

  private ClientConfiguration buildClientConfig() {
    ClientConfigurationBuilder builder = ClientConfiguration.newBuilder()
      .setEndpoints(config.endpoints().trim())
      .setRequestTimeout(Duration.ofMillis(Math.max(500L, config.requestTimeoutMs())))
      .enableSsl(config.sslEnabled());
    if (config.namespace() != null && !config.namespace().isBlank()) {
      builder.setNamespace(config.namespace().trim());
    }
    if (config.accessKey() != null && !config.accessKey().isBlank()
      && config.secretKey() != null && !config.secretKey().isBlank()) {
      builder.setCredentialProvider(new StaticSessionCredentialsProvider(
        config.accessKey().trim(), config.secretKey().trim()));
    }
    return builder.build();
  }

  @Override
  public Future<Void> close() {
    if (!stopped.compareAndSet(false, true)) {
      return Future.succeededFuture();
    }
    return vertx.executeBlocking(() -> {
      for (SimpleConsumer c : consumers) {
        try {
          c.close();
        } catch (Exception e) {
          LOG.warn("关闭 RocketMQ SimpleConsumer 异常: {}", e.getMessage());
        }
      }
      consumers.clear();
      Producer currentProducer = this.producer;
      this.producer = null;
      if (currentProducer != null) {
        try {
          currentProducer.close();
        } catch (Exception e) {
          LOG.warn("关闭 RocketMQ Producer 异常: {}", e.getMessage());
        }
      }
      LOG.info("RocketMQ 5.x 传输层已关闭");
      return null;
    });
  }
}
