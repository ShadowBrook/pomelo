package com.github.moxib.pomelo.ai.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;

import java.util.List;

/**
 * 单条 SSE 事件的协议解析：把供应商格式归一化为「思考增量 / 正文增量 / 终态 / 错误」。
 * 实现按协议格式划分（OpenAI 兼容 / Anthropic），与具体供应商无关。
 */
public interface StreamParser {

  /** 一个增量片段 */
  record Delta(StreamProto.ContentKind kind, String text) {
  }

  /** 单事件解析结果 */
  record Result(List<Delta> deltas, boolean done, String error) {

    public static Result empty() {
      return new Result(List.of(), false, null);
    }

    public static Result of(StreamProto.ContentKind kind, String text) {
      return text == null || text.isEmpty()
        ? empty()
        : new Result(List.of(new Delta(kind, text)), false, null);
    }

    public static Result finished() {
      return new Result(List.of(), true, null);
    }

    public static Result error(String message) {
      return new Result(List.of(), false, message);
    }
  }

  Result onEvent(String event, String data);
}
