package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.ai.AiBotConfig;
import com.github.moxib.pomelo.llm.LlmClient;
import com.github.moxib.pomelo.llm.LlmMessage;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.chat.ChatProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.google.protobuf.ByteString;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_C2C_NOTIFY_VALUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * NotifyHandler 分拣规则：只认领「发给我 + 带 stream_id + 文本」的 C2C_NOTIFY，
 * 自己的回显 / 无 stream_id / 非文本一律忽略。
 */
@DisplayName("NotifyHandler 流认领")
class NotifyHandlerTest {

  private static final long BOT_ID = 200L;
  private static final long USER_ID = 100L;
  private static final long STREAM_ID = 355239648642994176L;

  private Vertx vertx;

  /** 捕获型 LLM：记录入参，不发任何 delta（会话保持 pending 状态即可） */
  private static final class CapturingLlm implements LlmClient {
    final AtomicReference<String> lastText = new AtomicReference<>();
    final CountDownLatch called = new CountDownLatch(1);

    @Override
    public void stream(List<LlmMessage> history, String userText, Listener listener) {
      lastText.set(userText);
      called.countDown();
    }
  }

  @BeforeEach
  void setUp() {
    vertx = Vertx.vertx();
  }

  @AfterEach
  void tearDown() {
    CountDownLatch latch = new CountDownLatch(1);
    vertx.close().onComplete(ar -> latch.countDown());
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static ImMessage c2cNotifyFrame(long senderId, long recipientId, String text, String streamId, int msgType) {
    CommonProto.MessageContent.Builder content = CommonProto.MessageContent.newBuilder()
      .setMsgTypeValue(msgType)
      .setContent(ByteString.copyFromUtf8(text));
    if (streamId != null) {
      content.putExt("stream_id", streamId);
    }
    ChatProto.C2CNotify notify = ChatProto.C2CNotify.newBuilder()
      .setSenderId(senderId)
      .setRecipientId(recipientId)
      .setSeq(1)
      .setMessage(content)
      .build();
    return ImMessage.builder()
      .magic(ImMessage.MAGIC_NUMBER)
      .version(ImMessage.WIRE_PROTOCOL_VERSION)
      .codecId((byte) 0)
      .cmd(CMD_C2C_NOTIFY_VALUE)
      .messageId("")
      .body(notify.toByteArray())
      .varHeaders(Map.of())
      .build();
  }

  private NotifyHandler newHandler(CapturingLlm llm) {
    AiBotConfig config = new AiBotConfig(
      "http://127.0.0.1:8888", "127.0.0.1", 9000, false,
      "bot", "pass", "echo",
      "https://api.deepseek.com", "", "deepseek-chat",
      "", 2048, "2023-06-01", 40, 8, 6, false, false);
    return new NotifyHandler(vertx, config, llm,
      () -> BOT_ID,
      chunk -> Future.succeededFuture(StreamProto.StreamPublishResp.newBuilder().setCode(0).build()));
  }

  @Test
  @DisplayName("发给我且带 stream_id 的文本消息被认领，用户文本交给 LLM")
  void claimsAddressedTextWithStreamId() throws Exception {
    CapturingLlm llm = new CapturingLlm();
    NotifyHandler handler = newHandler(llm);

    handler.handle(c2cNotifyFrame(USER_ID, BOT_ID, "帮我看看", String.valueOf(STREAM_ID), 1));

    assertTrue(llm.called.await(5, TimeUnit.SECONDS), "应触发 LLM 调用");
    assertEquals("帮我看看", llm.lastText.get());
    assertEquals(1, handler.activeSessions());
  }

  @Test
  @DisplayName("非发给我的（自己的多端回显）不认领")
  void ignoresOwnEcho() throws Exception {
    CapturingLlm llm = new CapturingLlm();
    NotifyHandler handler = newHandler(llm);

    handler.handle(c2cNotifyFrame(BOT_ID, USER_ID, "回显", String.valueOf(STREAM_ID), 1));

    // latch 初始 count=1：保持 1 说明 LLM 从未被调用
    assertEquals(1, llm.called.getCount(), "不应触发 LLM");
    assertEquals(0, handler.activeSessions());
  }

  @Test
  @DisplayName("无 stream_id（离线补拉/通道未开）与非文本消息不认领")
  void ignoresMissingStreamIdAndNonText() throws Exception {
    CapturingLlm llm = new CapturingLlm();
    NotifyHandler handler = newHandler(llm);

    handler.handle(c2cNotifyFrame(USER_ID, BOT_ID, "老消息", null, 1));
    handler.handle(c2cNotifyFrame(USER_ID, BOT_ID, "图片", String.valueOf(STREAM_ID), 2));

    assertEquals(1, llm.called.getCount(), "不应触发 LLM");
    assertEquals(0, handler.activeSessions());
  }

  @Test
  @DisplayName("Markdown 类型（msgType=10）的用户提问同样被认领，且受 maxConcurrentStreams 上限保护")
  void claimsMarkdownAndEnforcesMaxConcurrentStreams() throws Exception {
    CapturingLlm llm = new CapturingLlm();
    AiBotConfig config = new AiBotConfig(
      "http://127.0.0.1:8888", "127.0.0.1", 9000, false,
      "bot", "pass", "echo",
      "https://api.deepseek.com", "", "deepseek-chat",
      "", 2048, "2023-06-01", 40, 1, 6, false, false);
    NotifyHandler handler = new NotifyHandler(vertx, config, llm,
      () -> BOT_ID,
      chunk -> Future.succeededFuture(StreamProto.StreamPublishResp.newBuilder().setCode(0).build()));

    // msgType=10 (MARKDOWN) 应被认领
    handler.handle(c2cNotifyFrame(USER_ID, BOT_ID, "**粗体问题**", String.valueOf(STREAM_ID), 10));
    assertTrue(llm.called.await(5, TimeUnit.SECONDS));
    assertEquals("**粗体问题**", llm.lastText.get());
    assertEquals(1, handler.activeSessions());

    // maxConcurrentStreams=1 已占满时，新流应被保护性跳过
    handler.handle(c2cNotifyFrame(USER_ID, BOT_ID, "超出并发上限", String.valueOf(STREAM_ID + 1), 1));
    assertEquals(1, handler.activeSessions(), "超出并发上限的新流不应继续堆积");
    assertEquals("**粗体问题**", llm.lastText.get());
  }
}
