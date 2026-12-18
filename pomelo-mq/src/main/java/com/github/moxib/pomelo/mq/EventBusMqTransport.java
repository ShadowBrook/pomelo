package com.github.moxib.pomelo.mq;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.MessageConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * 基于 Vert.x EventBus 的默认消息传输（零外部 MQ 依赖）。
 * 使用 {@code send} 语义模拟 RocketMQ 消费组竞争消费；
 * 若消息携带 {@code deliveryTimestampMs}，用本地 {@code vertx.setTimer} 做轻量延迟。
 */
public final class EventBusMqTransport implements MqTransport {

  private static final Logger LOG = LoggerFactory.getLogger(EventBusMqTransport.class);
  private static final String ADDRESS_PREFIX = "mq.";

  private final Vertx vertx;
  private final List<MessageConsumer<Buffer>> consumers = new CopyOnWriteArrayList<>();

  public EventBusMqTransport(Vertx vertx) {
    this.vertx = vertx;
  }

  @Override
  public MqConfig.MqType type() {
    return MqConfig.MqType.EVENTBUS;
  }

  @Override
  public Future<Void> start() {
    return Future.succeededFuture();
  }

  @Override
  public Future<Void> publish(MqMessage message) {
    String addr = ADDRESS_PREFIX + message.topic();
    Buffer encoded = MqMessageCodec.encode(message);
    Long deliveryAt = message.deliveryTimestampMs();
    if (deliveryAt != null) {
      long delayMs = deliveryAt - System.currentTimeMillis();
      if (delayMs > 0) {
        vertx.setTimer(delayMs, id -> vertx.eventBus().send(addr, encoded));
        return Future.succeededFuture();
      }
    }
    vertx.eventBus().send(addr, encoded);
    return Future.succeededFuture();
  }

  @Override
  public Future<Void> subscribe(String topic, String tagExpression, Function<MqMessage, Future<Void>> handler) {
    String addr = ADDRESS_PREFIX + topic;
    boolean matchAll = tagExpression == null || tagExpression.isBlank() || "*".equals(tagExpression.trim());
    MessageConsumer<Buffer> consumer = vertx.eventBus().consumer(addr, raw -> {
      MqMessage msg = MqMessageCodec.decode(raw.body());
      if (!matchAll && !tagExpression.equals(msg.tag())) {
        return;
      }
      try {
        handler.apply(msg).onFailure(e ->
          LOG.warn("EventBus MQ 消费失败 topic={} key={}: {}", topic, msg.key(), e.getMessage()));
      } catch (Exception e) {
        LOG.warn("EventBus MQ 消费异常 topic={} key={}: {}", topic, msg.key(), e.getMessage());
      }
    });
    consumers.add(consumer);
    return Future.succeededFuture();
  }

  @Override
  public Future<Void> close() {
    List<Future<Void>> unregs = new ArrayList<>(consumers.size());
    for (MessageConsumer<Buffer> c : consumers) {
      unregs.add(c.unregister());
    }
    consumers.clear();
    return Future.all(unregs).mapEmpty();
  }
}
