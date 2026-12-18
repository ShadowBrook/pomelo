package com.github.moxib.pomelo.mq;

import io.vertx.core.Future;

import java.util.function.Function;

/**
 * Vert.x 风格异步消息传输接口（屏蔽 EventBus 与 RocketMQ 5.x 差异）。
 */
public interface MqTransport {

  /** 传输实现类型 */
  MqConfig.MqType type();

  /** 启动底层传输（RocketMQ 会在 worker 线程完成建连与路由预拉取；EventBus 为空操作） */
  Future<Void> start();

  /** 异步发布消息，回调切回调用方 Vert.x EventLoop */
  Future<Void> publish(MqMessage message);

  /**
   * 异步订阅指定 Topic（tagExpression 如 "*" 或 "c2g"）。
   * handler 返回成功 Future 时确认消息；返回失败时不 ack（由底层重试/死信）。
   */
  Future<Void> subscribe(String topic, String tagExpression, Function<MqMessage, Future<Void>> handler);

  /** 优雅关闭生产者与消费者 */
  Future<Void> close();
}
