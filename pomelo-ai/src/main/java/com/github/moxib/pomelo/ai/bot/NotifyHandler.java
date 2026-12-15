package com.github.moxib.pomelo.ai.bot;

import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.proto.chat.ChatProto;
import com.github.moxib.pomelo.proto.common.CommonProto;
import com.github.moxib.pomelo.proto.stream.StreamProto;
import com.github.moxib.pomelo.ai.AiBotConfig;
import com.github.moxib.pomelo.ai.gateway.GatewayClient;
import com.github.moxib.pomelo.llm.ChatMemory;
import com.github.moxib.pomelo.llm.LlmClient;
import io.vertx.core.Vertx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_C2C_NOTIFY_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.Cmd.CMD_STREAM_PUBLISH_REQ_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_MARKDOWN_VALUE;
import static com.github.moxib.pomelo.proto.common.CommonProto.MsgType.MSG_TYPE_TEXT_VALUE;

/**
 * 推送分拣：只认领「发给我这个 bot 的、带 stream_id 的文本 C2C_NOTIFY」，
 * 其余（自己的多端回显、离线补拉记录、非文本消息）一律忽略。
 * 每条认领的消息起一个 StreamSession，并把 LLM 回调桥接进去。
 */
public final class NotifyHandler {

  private static final Logger LOG = LoggerFactory.getLogger(NotifyHandler.class);

  /**
   * 回复正文的 msg_type：echo 与 DeepSeek 输出均为 markdown，随分片声明并随收尾落库。
   * 换接入纯文本模型时改回 MSG_TYPE_TEXT_VALUE。
   */
  private static final int REPLY_MSG_TYPE = MSG_TYPE_MARKDOWN_VALUE;

  private final Vertx vertx;
  private final AiBotConfig config;
  private volatile LlmClient llm;
  // selfId 与分片上行都延迟注入：登录前 selfId 未知，也便于测试替换
  private final LongSupplier selfId;
  private final StreamSession.ChunkSender chunkSender;
  private final ChatMemory memory;
  private final Map<Long, StreamSession> sessions = new ConcurrentHashMap<>();

  public NotifyHandler(Vertx vertx, AiBotConfig config, LlmClient llm,
                       LongSupplier selfId, StreamSession.ChunkSender chunkSender) {
    this(vertx, config, llm, selfId, chunkSender, new ChatMemory(config.historyTurns()));
  }

  public NotifyHandler(Vertx vertx, AiBotConfig config, LlmClient llm,
                       LongSupplier selfId, StreamSession.ChunkSender chunkSender,
                       ChatMemory memory) {
    this.vertx = vertx;
    this.config = config;
    this.llm = llm;
    this.selfId = selfId;
    this.chunkSender = chunkSender;
    this.memory = memory;
  }

  /** 热更新 LLM 客户端并关闭旧实例 */
  public void reloadLlm(LlmClient next) {
    if (next == null) {
      return;
    }
    LlmClient prev = this.llm;
    this.llm = next;
    if (prev != null && prev != next) {
      prev.close();
    }
  }

  public LlmClient currentLlm() {
    return llm;
  }

  /** 生产接线：分片经 GatewayClient 上行并解出 StreamPublishResp（测试不走这里） */
  public static StreamSession.ChunkSender senderThrough(GatewayClient gateway) {
    return chunk -> gateway.request(CMD_STREAM_PUBLISH_REQ_VALUE,
        StreamProto.StreamPublishReq.newBuilder().setChunk(chunk).build(),
        Map.of("userId", String.valueOf(gateway.selfId())))
      .map(resp -> {
        try {
          return StreamProto.StreamPublishResp.parseFrom(resp.getBody());
        } catch (Exception e) {
          throw new IllegalStateException("StreamPublishResp 解析失败", e);
        }
      });
  }

  public void handle(ImMessage frame) {
    if (frame.getCmd() != CMD_C2C_NOTIFY_VALUE) {
      return;
    }
    ChatProto.C2CNotify notify;
    try {
      notify = ChatProto.C2CNotify.parseFrom(frame.getBody());
    } catch (Exception e) {
      LOG.warn("C2C_NOTIFY 解析失败，忽略", e);
      return;
    }
    long myId = selfId.getAsLong();
    if (notify.getRecipientId() != myId) {
      // 自己消息的多端回显（senderId==selfId 也被这条挡住）
      return;
    }
    String streamIdRaw = notify.getMessage().getExtMap().get("stream_id");
    if (streamIdRaw == null || streamIdRaw.isEmpty()) {
      // 通道未开/离线补拉的历史记录：没有预下发的流，无法流式回复
      LOG.info("无 stream_id 的消息（离线补拉或通道未开），跳过: sender={}", notify.getSenderId());
      return;
    }
    int msgType = notify.getMessage().getMsgTypeValue();
    if (msgType != MSG_TYPE_TEXT_VALUE && msgType != MSG_TYPE_MARKDOWN_VALUE) {
      LOG.info("非文本消息不回复: msgType={}", msgType);
      return;
    }
    long streamId;
    try {
      streamId = Long.parseLong(streamIdRaw);
    } catch (NumberFormatException e) {
      LOG.warn("stream_id 非法: {}", streamIdRaw);
      return;
    }
    if (sessions.containsKey(streamId)) {
      return;
    }
    int maxConcurrent = config.maxConcurrentStreams();
    if (maxConcurrent > 0 && sessions.size() >= maxConcurrent) {
      LOG.warn("活跃流已达并发上限 {}，跳过新请求: streamId={} sender={}",
        maxConcurrent, streamId, notify.getSenderId());
      return;
    }
    String userText = notify.getMessage().getContent().toStringUtf8();
    LOG.info("认领流: streamId={} from={} text={}字", streamId, notify.getSenderId(), userText.length());

    StreamSession session = new StreamSession(vertx, streamId, myId, notify.getSenderId(),
      REPLY_MSG_TYPE, config.batchIntervalMs(), chunkSender, () -> sessions.remove(streamId));
    sessions.put(streamId, session);
    long userId = notify.getSenderId();
    StringBuilder answer = new StringBuilder();
    llm.stream(memory.history(userId), userText, new LlmClient.Listener() {
      @Override
      public void onDelta(StreamProto.ContentKind kind, String text) {
        if (kind == StreamProto.ContentKind.CONTENT_KIND_ANSWER) {
          answer.append(text);
        }
        session.onDelta(kind.getNumber(), text);
      }

      @Override
      public void onFinished() {
        session.finish();
        // 只有正常完成的回复才写入上下文（中断/出错的半截答案会污染后续对话）
        memory.record(userId, userText, answer.toString());
      }

      @Override
      public void onError(Throwable t) {
        session.abort(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
      }
    });
  }

  /** 当前活跃会话数（观测用） */
  public int activeSessions() {
    return sessions.size();
  }
}
