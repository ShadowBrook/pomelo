package com.github.moxib.pomelo.mq;

import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link MqTransport} 工厂：按 {@code mq.type} 配置选择 EventBus（默认）或 RocketMQ 5.x。
 */
public final class MqTransportFactory {

  private static final Logger LOG = LoggerFactory.getLogger(MqTransportFactory.class);

  private MqTransportFactory() {}

  public static MqTransport create(Vertx vertx) {
    return create(vertx, MqConfig.fromConfig());
  }

  public static MqTransport create(Vertx vertx, MqConfig config) {
    if (config.useRocketMq()) {
      LOG.info("MQ 传输模式: rocketmq (endpoints={})", config.endpoints());
      return new RocketMqTransport(vertx, config);
    }
    if (config.type() == MqConfig.MqType.ROCKETMQ) {
      LOG.warn("mq.type=rocketmq 但 mq.rocketmq.endpoints 为空，自动回退 eventbus 模式");
    } else {
      LOG.info("MQ 传输模式: eventbus（默认轻量模式）");
    }
    return new EventBusMqTransport(vertx);
  }
}
