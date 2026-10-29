package com.github.moxib.pomelo.ai.llm;

import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SSE 行解析：TCP 分片不落在行边界时不能坏行、不能坏中文；
 * 支持 CRLF、多行 data、注释与 id 行。
 */
@DisplayName("SseParser 行切分")
class SseParserTest {

  private final List<String> events = new ArrayList<>();
  private final SseParser parser = new SseParser((event, data) -> events.add(event + "|" + data));

  @Test
  @DisplayName("按空行分派事件；无 event 行的数据事件名为空")
  void dispatchesOnBlankLine() {
    parser.accept(Buffer.buffer("data: {\"a\":1}\n\n"));
    assertEquals(List.of("|{\"a\":1}"), events);
  }

  @Test
  @DisplayName("chunk 切在行中间：跨 chunk 拼接后仍完整")
  void survivesSplitAcrossChunks() {
    parser.accept(Buffer.buffer("data: {\"cont"));
    parser.accept(Buffer.buffer("ent\":\"你好\"}\n\n"));
    assertEquals(List.of("|{\"content\":\"你好\"}"), events);
  }

  @Test
  @DisplayName("chunk 切在多字节字符中间：不产生乱码")
  void survivesSplitInsideMultibyteChar() {
    byte[] line = "data: 中文\n\n".getBytes(StandardCharsets.UTF_8);
    // 「中」的 UTF-8 三字节跨两个 chunk
    parser.accept(Buffer.buffer(java.util.Arrays.copyOfRange(line, 0, 7)));
    parser.accept(Buffer.buffer(java.util.Arrays.copyOfRange(line, 7, line.length)));
    assertEquals(List.of("|中文"), events);
  }

  @Test
  @DisplayName("CRLF、注释行、id 行与多行 data")
  void handlesCrlfCommentsAndMultiLineData() {
    parser.accept(Buffer.buffer(": keep-alive\r\nid: 42\r\nevent: delta\r\ndata: line1\r\ndata: line2\r\n\r\n"));
    assertEquals(List.of("delta|line1\nline2"), events);
  }

  @Test
  @DisplayName("data: 后无空格也正确（仅去掉一个前导空格）")
  void keepsLeadingSpacesBeyondOne() {
    parser.accept(Buffer.buffer("data:  two-spaces\n\n"));
    assertEquals(List.of("| two-spaces"), events);
  }
}
