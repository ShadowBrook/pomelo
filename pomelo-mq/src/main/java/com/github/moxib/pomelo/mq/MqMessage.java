package com.github.moxib.pomelo.mq;

import java.util.Map;

/**
 * 传输无关的异步消息信封。
 */
public record MqMessage(
  String topic,
  String tag,
  String key,
  byte[] body,
  Map<String, String> properties,
  Long deliveryTimestampMs
) {

  public static MqMessage of(String topic, String tag, String key, byte[] body) {
    return new MqMessage(topic, tag, key, body, Map.of(), null);
  }

  public static MqMessage of(String topic, byte[] body) {
    return new MqMessage(topic, "", "", body, Map.of(), null);
  }

  public MqMessage withDelay(long deliveryTimestampMs) {
    return new MqMessage(topic, tag, key, body, properties, deliveryTimestampMs);
  }
}
