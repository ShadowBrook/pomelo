package com.github.moxib.pomelo.ai.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;

import java.util.List;

/**
 * LLM 流式客户端抽象：屏蔽 OpenAI 兼容 / Anthropic / echo mock 的差异。
 * <p>
 * 回调约定（在 Vert.x 线程上串行触发，实现方不得阻塞）：
 * onDelta 可能多次（kind 区分思考/正文），onFinished / onError 恰好在终态触发一次，
 * 二者之后不再有回调。发送方（StreamSession）按回调顺序累计并合批上行。
 */
public interface LlmClient {

  /**
   * 发起流式生成。
   *
   * @param history  历史轮次（旧→新，含 user/assistant），可为空
   * @param userText 本轮用户消息
   */
  void stream(List<LlmMessage> history, String userText, Listener listener);

  interface Listener {
    void onDelta(StreamProto.ContentKind kind, String text);

    void onFinished();

    void onError(Throwable t);
  }

  /** 进程退出前释放底层资源（HTTP 客户端等） */
  default void close() {
  }
}
