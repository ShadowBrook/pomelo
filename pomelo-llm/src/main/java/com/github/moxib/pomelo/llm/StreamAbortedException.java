package com.github.moxib.pomelo.llm;

/**
 * 模型流在正常结束标记之前中断：看门狗超时、连接提前关闭，
 * 或 finish_reason 表明输出被截断。
 * <p>
 * 调用方据此区分「正常完成」与「半截回答」，避免把截断内容当作完整回复落库。
 */
public class StreamAbortedException extends RuntimeException {

  public StreamAbortedException(String message) {
    super(message);
  }
}
