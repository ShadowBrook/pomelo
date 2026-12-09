package com.github.moxib.pomelo.llm;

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

  /**
   * 单事件解析结果。
   *
   * @param truncated 供应商明确表示输出被截断（finish_reason=length 等）；
   *                  调用方必须按失败处理，不能当正常完成
   */
  record Result(List<Delta> deltas, boolean done, boolean truncated, String error) {

    public static Result empty() {
      return new Result(List.of(), false, false, null);
    }

    public static Result of(StreamProto.ContentKind kind, String text) {
      return text == null || text.isEmpty()
        ? empty()
        : new Result(List.of(new Delta(kind, text)), false, false, null);
    }

    public static Result finished() {
      return new Result(List.of(), true, false, null);
    }

    public static Result truncated(String reason) {
      return new Result(List.of(), false, true, reason);
    }

    public static Result error(String message) {
      return new Result(List.of(), false, false, message);
    }
  }

  Result onEvent(String event, String data);
}
