package com.github.moxib.pomelo.logic.model;

/**
 * 预期流登记：C2C 投递目标为 bot 时由服务端预分配 stream_id 并登记
 * bot 与目标用户的绑定关系，bot 上行分片时校验归属。
 */
public record StreamExpectation(long streamId, long botId, long recipientId) {
}
