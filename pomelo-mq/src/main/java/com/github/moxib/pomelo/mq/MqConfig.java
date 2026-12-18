package com.github.moxib.pomelo.mq;

import com.github.moxib.pomelo.config.ConfigHolder;

import java.util.Locale;

/**
 * 异步消息传输配置（默认 eventbus，无需外部 MQ）。
 */
public record MqConfig(
  MqType type,
  String endpoints,
  String groupPushTopic,
  String consumerGroup,
  String accessKey,
  String secretKey,
  String namespace,
  long requestTimeoutMs,
  int maxAttempts,
  int pollBatchSize,
  long awaitDurationSec,
  long invisibleDurationSec,
  boolean sslEnabled
) {

  public MqConfig(
      MqType type,
      String endpoints,
      String groupPushTopic,
      String consumerGroup,
      String accessKey,
      String secretKey,
      String namespace,
      long requestTimeoutMs,
      int maxAttempts,
      int pollBatchSize,
      long awaitDurationSec,
      long invisibleDurationSec) {
    this(type, endpoints, groupPushTopic, consumerGroup, accessKey, secretKey, namespace,
      requestTimeoutMs, maxAttempts, pollBatchSize, awaitDurationSec, invisibleDurationSec, false);
  }

  public enum MqType {
    EVENTBUS,
    ROCKETMQ;

    public static MqType parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return EVENTBUS;
      }
      return switch (raw.trim().toLowerCase(Locale.ROOT)) {
        case "rocketmq" -> ROCKETMQ;
        default -> EVENTBUS;
      };
    }
  }

  public static MqConfig fromConfig() {
    return new MqConfig(
      MqType.parse(ConfigHolder.getString("mq.type", "eventbus")),
      ConfigHolder.getString("mq.rocketmq.endpoints", ""),
      ConfigHolder.getString("mq.rocketmq.groupPushTopic", "pomelo-group-push"),
      ConfigHolder.getString("mq.rocketmq.consumerGroup", "pomelo-push-consumer"),
      ConfigHolder.getString("mq.rocketmq.accessKey", ""),
      ConfigHolder.getString("mq.rocketmq.secretKey", ""),
      ConfigHolder.getString("mq.rocketmq.namespace", ""),
      ConfigHolder.getLong("mq.rocketmq.requestTimeoutMs", 3_000L),
      ConfigHolder.getInt("mq.rocketmq.maxAttempts", 2),
      ConfigHolder.getInt("mq.rocketmq.pollBatchSize", 32),
      ConfigHolder.getLong("mq.rocketmq.awaitDurationSec", 15L),
      ConfigHolder.getLong("mq.rocketmq.invisibleDurationSec", 30L),
      ConfigHolder.getBoolean("mq.rocketmq.sslEnabled", false)
    );
  }

  public boolean useRocketMq() {
    return type == MqType.ROCKETMQ && endpoints != null && !endpoints.isBlank();
  }
}
