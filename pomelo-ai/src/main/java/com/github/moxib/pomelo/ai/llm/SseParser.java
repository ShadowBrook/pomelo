package com.github.moxib.pomelo.ai.llm;

import io.vertx.core.buffer.Buffer;

import java.nio.charset.StandardCharsets;

/**
 * Server-Sent Events 行解析：字节流 → 完整事件。
 * <p>
 * 只按 '\n' 切行、按完整行解码 UTF-8——多字节字符不会跨 chunk 被切坏
 * （TCP 分片不保证落在行边界，按 chunk 直接 decode 会产生乱码）。
 * 支持 CRLF、`data:` 多行拼接（按规范以 '\n' 连接）、`:` 注释与 id/retry 行忽略。
 */
public final class SseParser {

  public interface EventHandler {
    /** event 为事件名（可能为空，OpenAI 兼容流不发送 event 行）；data 为拼接后的数据 */
    void onEvent(String event, String data);
  }

  private final EventHandler handler;
  private Buffer pending = Buffer.buffer();
  private final StringBuilder data = new StringBuilder();
  private String event = "";

  public SseParser(EventHandler handler) {
    this.handler = handler;
  }

  public void accept(Buffer chunk) {
    pending.appendBuffer(chunk);
    int newline;
    while ((newline = indexOfNewline(pending)) >= 0) {
      String line = pending.getString(0, newline, StandardCharsets.UTF_8.name());
      pending = pending.length() == newline + 1
        ? Buffer.buffer()
        : pending.getBuffer(newline + 1, pending.length());
      handleLine(stripCr(line));
    }
  }

  private void handleLine(String line) {
    if (line.isEmpty()) {
      dispatch();
      return;
    }
    if (line.startsWith(":")) {
      // 注释/心跳行
      return;
    }
    if (line.startsWith("event:")) {
      event = valueOf(line, "event:");
      return;
    }
    if (line.startsWith("data:")) {
      if (data.length() > 0) {
        data.append('\n');
      }
      data.append(valueOf(line, "data:"));
    }
    // id: / retry: / 其他字段对增量对话无意义，忽略
  }

  private void dispatch() {
    if (data.length() > 0) {
      String payload = data.toString();
      String name = event;
      data.setLength(0);
      event = "";
      handler.onEvent(name, payload);
    }
  }

  /** "data: xxx" → "xxx"（仅去掉协议规定的单个前导空格） */
  private static String valueOf(String line, String prefix) {
    String v = line.substring(prefix.length());
    return v.startsWith(" ") ? v.substring(1) : v;
  }

  private static String stripCr(String line) {
    return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
  }

  private static int indexOfNewline(Buffer buf) {
    for (int i = 0; i < buf.length(); i++) {
      if (buf.getByte(i) == '\n') {
        return i;
      }
    }
    return -1;
  }
}
