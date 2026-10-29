package com.github.moxib.pomelo.ai.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * 假流式 LLM（PR1 端到端验收用）：先吐一小段「思考」分片（驱动思考折叠区），
 * 再把用户文本包成 markdown 回显、按固定节奏吐正文分片。
 * 无 API key、无外网依赖即可验证 打字机 → 收尾落库 → 气泡升级 全链路。
 */
public final class EchoLlmClient implements LlmClient {

  private static final Logger LOG = LoggerFactory.getLogger(EchoLlmClient.class);

  /** 每片字符数与间隔：节奏压到肉眼可见的打字机速度，总时长 = 片数 × 间隔 */
  static final int CHARS_PER_CHUNK = 8;
  static final long CHUNK_INTERVAL_MS = 60;

  private final Vertx vertx;

  public EchoLlmClient(Vertx vertx) {
    this.vertx = vertx;
  }

  @Override
  public void stream(List<LlmMessage> history, String userText, Listener listener) {
    Deque<Object[]> script = new ArrayDeque<>();
    String reasoning = history.isEmpty()
      ? "收到 " + userText.length() + " 个字，echo 直接回显，不需要真的思考。"
      : "收到 " + userText.length() + " 个字（带 " + history.size() + " 条历史），echo 直接回显。";
    for (String piece : split(reasoning, 6)) {
      script.add(new Object[]{StreamProto.ContentKind.CONTENT_KIND_REASONING, piece});
    }
    String answer = "> **回声测试**\n\n" + userText;
    for (String piece : split(answer, CHARS_PER_CHUNK)) {
      script.add(new Object[]{StreamProto.ContentKind.CONTENT_KIND_ANSWER, piece});
    }
    emit(script, listener);
  }

  /** 逐片定时发射；终态（finished）恰触发一次 */
  private void emit(Deque<Object[]> remaining, Listener listener) {
    if (remaining.isEmpty()) {
      listener.onFinished();
      return;
    }
    Object[] next = remaining.poll();
    vertx.setTimer(CHUNK_INTERVAL_MS, t -> {
      try {
        listener.onDelta((StreamProto.ContentKind) next[0], (String) next[1]);
        emit(remaining, listener);
      } catch (Exception e) {
        LOG.warn("echo 发射回调异常，终止本条流", e);
      }
    });
  }

  private static List<String> split(String text, int size) {
    List<String> parts = new ArrayList<>();
    for (int i = 0; i < text.length(); i += size) {
      parts.add(text.substring(i, Math.min(text.length(), i + size)));
    }
    return parts;
  }
}
