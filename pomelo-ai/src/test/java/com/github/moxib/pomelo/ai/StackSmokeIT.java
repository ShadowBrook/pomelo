package com.github.moxib.pomelo.ai;

import com.github.moxib.pomelo.ai.gateway.GatewayClient;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.chat.ChatProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.google.protobuf.ByteString;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_C2C_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_NOTIFY_VALUE;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 栈级端到端冒烟（默认跳过，只有显式开开关才跑）：
 *
 * <pre>
 *   POMELO_STACK_SMOKE=1 POMELO_AI_BOT_USER_ID=&lt;bot id&gt; \
 *     ./mvnw test -pl pomelo-ai -Dtest=StackSmokeIT -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 *
 * 链路：注册临时用户 → HTTP 登录 → TCP 网关认证 → C2C 发给 bot
 * → bot 调 LLM（容器内默认 echo）→ 服务端转推 CMD_STREAM_NOTIFY → 本测试收到分片。
 * 收尾正式消息不推送（服务端只落库），由调用方补一条 SQL 断言（见阶段三文档）。
 */
@EnabledIfEnvironmentVariable(named = "POMELO_STACK_SMOKE", matches = "1")
class StackSmokeIT {

  private static final String API = System.getenv().getOrDefault("POMELO_SMOKE_API", "https://127.0.0.1:8888");
  private static final String GATEWAY_HOST = System.getenv().getOrDefault("POMELO_SMOKE_GATEWAY_HOST", "127.0.0.1");
  private static final int GATEWAY_PORT = Integer.parseInt(System.getenv().getOrDefault("POMELO_SMOKE_GATEWAY_PORT", "9000"));

  @Test
  void userMessageReachesBotAndStreamsBack() throws Exception {
    long botId = Long.parseLong(System.getenv("POMELO_AI_BOT_USER_ID"));
    Vertx vertx = Vertx.vertx();
    String userName = "smoke_" + System.currentTimeMillis();
    GatewayClient user = null;
    try {
      String userId = register(vertx, userName, "smoke-pass-123");
      AiBotConfig config = new AiBotConfig(
        API, GATEWAY_HOST, GATEWAY_PORT, true,
        userName, "smoke-pass-123", "echo",
        "", "", "", "", 1024, "2023-06-01", 150, 8, 6, true, true);
      user = new GatewayClient(vertx, config);

      List<StreamProto.StreamChunk> chunks = new CopyOnWriteArrayList<>();
      user.setPushListener(frame -> {
        if (frame.getCmd() == CMD_STREAM_NOTIFY_VALUE) {
          try {
            chunks.add(StreamProto.StreamChunk.parseFrom(frame.getBody()));
          } catch (Exception ignored) {
            // 解析失败按未收到处理
          }
        }
      });
      user.start().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);

      ChatProto.C2CReq req = ChatProto.C2CReq.newBuilder()
        .setSenderId(Long.parseLong(userId))
        .setRecipientId(botId)
        .setMessage(CommonProto.MessageContent.newBuilder()
          .setMsgTypeValue(CommonProto.MsgType.MSG_TYPE_TEXT_VALUE)
          .setContent(ByteString.copyFromUtf8("你好，用一句话介绍你自己")))
        .build();
      user.request(CMD_C2C_REQ_VALUE, req, Map.of("userId", userId))
        .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);

      // 只等正文：思考分片取决于模型是否输出 reasoning_content/thinking_delta
      //（deepseek-flash 等非思考模型没有），不能作为链路判据
      long deadline = System.currentTimeMillis() + 30_000;
      while (System.currentTimeMillis() < deadline) {
        boolean hasAnswer = chunks.stream().anyMatch(c ->
          c.getKind() == StreamProto.ContentKind.CONTENT_KIND_ANSWER && !c.getDelta().isEmpty());
        if (hasAnswer) {
          break;
        }
        Thread.sleep(200);
      }
      System.out.printf("[smoke] 收到 %d 个流式分片：思考=%s 正文=%s%n", chunks.size(),
        chunks.stream().anyMatch(c -> c.getKind() == StreamProto.ContentKind.CONTENT_KIND_REASONING),
        chunks.stream().anyMatch(c -> c.getKind() == StreamProto.ContentKind.CONTENT_KIND_ANSWER));
      assertTrue(chunks.stream().anyMatch(c -> c.getKind() == StreamProto.ContentKind.CONTENT_KIND_ANSWER
        && !c.getDelta().isEmpty()), "应收到正文分片");
      // seq_no 按流（stream_id）单调：bot 与代答切换瞬间可能同时收到两条流的分片，
      // 跨流比较没有意义；同一流内必须严格递增
      Map<Long, List<Integer>> seqsByStream = new LinkedHashMap<>();
      for (StreamProto.StreamChunk c : chunks) {
        seqsByStream.computeIfAbsent(c.getStreamId(), k -> new ArrayList<>()).add(c.getSeqNo());
      }
      seqsByStream.forEach((sid, seqs) -> {
        for (int i = 1; i < seqs.size(); i++) {
          assertTrue(seqs.get(i) > seqs.get(i - 1), "同一流内 seq_no 应严格递增: stream=" + sid + " seqs=" + seqs);
        }
      });
      System.out.println("[smoke] botId=" + botId + " userId=" + userId + "（收尾落库断言见 SQL）");
    } finally {
      if (user != null) {
        user.shutdown();
      }
      Future<Void> close = vertx.close();
      close.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
  }

  private static String register(Vertx vertx, String userName, String password) throws Exception {
    WebClient http = WebClient.create(vertx, new WebClientOptions()
      .setSsl(API.startsWith("https"))
      .setTrustAll(true)
      .setVerifyHost(false));
    JsonObject body = http.postAbs(API + "/api/user/register")
      .sendJsonObject(new JsonObject().put("userName", userName).put("password", password))
      .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS)
      .bodyAsJsonObject();
    String userId = body.getString("userId");
    assertTrue(userId != null && !userId.isEmpty(), "注册应返回 userId: " + body);
    return userId;
  }
}
