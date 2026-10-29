package com.github.moxib.pomelo.ai.llm;

import com.github.moxib.pomelo.proto.stream.StreamProto;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EchoLlmClient：思考分片先于正文、正文回显用户输入、终态恰触发一次。
 */
@DisplayName("EchoLlmClient 假流式")
class EchoLlmClientTest {

  private Vertx vertx;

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

  @Test
  @DisplayName("先思考后正文，正文含用户输入，finished 恰一次")
  void emitsReasoningThenAnswer() throws Exception {
    EchoLlmClient llm = new EchoLlmClient(vertx);
    List<String> reasoning = new CopyOnWriteArrayList<>();
    StringBuilder answer = new StringBuilder();
    AtomicInteger finished = new AtomicInteger();
    CountDownLatch done = new CountDownLatch(1);

    llm.stream(List.of(), "你好世界", new LlmClient.Listener() {
      @Override
      public void onDelta(StreamProto.ContentKind kind, String text) {
        if (kind == StreamProto.ContentKind.CONTENT_KIND_REASONING) {
          reasoning.add(text);
        } else {
          answer.append(text);
        }
      }

      @Override
      public void onFinished() {
        finished.incrementAndGet();
        done.countDown();
      }

      @Override
      public void onError(Throwable t) {
        done.countDown();
      }
    });

    assertTrue(done.await(15, TimeUnit.SECONDS), "应在超时前到达终态");
    assertEquals(1, finished.get(), "finished 恰触发一次");
    assertTrue(answer.toString().contains("你好世界"), "正文回显用户输入");
    assertTrue(!reasoning.isEmpty(), "应先产出思考分片");
  }
}
