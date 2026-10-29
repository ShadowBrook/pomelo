package com.github.moxib.pomelo.logic.model.requests;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.github.moxib.pomelo.proto.stream.StreamProto;

import java.util.Map;

/**
 * 流式分片上报请求 DTO（PB StreamPublishReq 映射）。
 * senderId 取自 body 仅供日志参考，服务端一律以网关覆写的会话身份头为准。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StreamPublishRequest(
  long streamId,
  long senderId,
  long recipientId,
  int seqNo,
  String delta,
  String fullText,
  boolean finish,
  String finishReason,
  long createdAt,
  Map<String, String> ext,
  int kind,
  int msgType
) {

  public static StreamPublishRequest fromProto(StreamProto.StreamPublishReq proto) {
    StreamProto.StreamChunk chunk = proto.getChunk();
    return new StreamPublishRequest(
      chunk.getStreamId(),
      chunk.getSenderId(),
      chunk.getRecipientId(),
      chunk.getSeqNo(),
      chunk.getDelta(),
      chunk.getFullText(),
      chunk.getFinish(),
      chunk.getFinishReason(),
      chunk.getCreatedAt(),
      chunk.getExtMap(),
      chunk.getKindValue(),
      chunk.getMsgType());
  }
}
