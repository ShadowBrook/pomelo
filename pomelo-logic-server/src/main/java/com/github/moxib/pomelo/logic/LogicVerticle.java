package com.github.moxib.pomelo.logic;

import com.github.moxib.pomelo.logic.admin.DynamicConfigService;
import com.github.moxib.pomelo.logic.ai.AiConfig;
import com.github.moxib.pomelo.logic.ai.AiReplyService;
import com.github.moxib.pomelo.logic.ai.BotPresence;
import com.github.moxib.pomelo.logic.ai.StreamService;
import com.github.moxib.pomelo.logic.auth.AuthService;
import com.github.moxib.pomelo.logic.call.CallService;
import com.github.moxib.pomelo.logic.call.LiveKitRoomClient;
import com.github.moxib.pomelo.logic.call.LiveKitTokenService;
import com.github.moxib.pomelo.logic.chat.AckService;
import com.github.moxib.pomelo.logic.chat.C2CService;
import com.github.moxib.pomelo.logic.chat.CtrlService;
import com.github.moxib.pomelo.logic.chat.PullService;
import com.github.moxib.pomelo.logic.friend.FriendService;
import com.github.moxib.pomelo.logic.group.C2GService;
import com.github.moxib.pomelo.logic.group.GroupAckService;
import com.github.moxib.pomelo.logic.group.GroupManagementService;
import com.github.moxib.pomelo.logic.group.GroupPullService;
import com.github.moxib.pomelo.logic.media.MinioMediaUrlSigner;
import com.github.moxib.pomelo.logic.media.UploadService;
import com.github.moxib.pomelo.logic.moderation.ContentFilter;
import com.github.moxib.pomelo.logic.moderation.ModerationRepository;
import com.github.moxib.pomelo.logic.moderation.PgModerationRepository;
import com.github.moxib.pomelo.logic.profile.ProfileService;
import com.github.moxib.pomelo.logic.shared.PushRouter;
import com.github.moxib.pomelo.mq.MqTransport;
import com.github.moxib.pomelo.common.ImMessage;
import com.github.moxib.pomelo.observability.TraceContext;
import com.github.moxib.pomelo.seqsvr.client.SeqClientService;
import com.github.moxib.pomelo.logic.id.SnowflakeIdGenerator;
import com.github.moxib.pomelo.logic.group.GroupMemberContextCache;
import com.github.moxib.pomelo.logic.media.MinioObjectPresigner;
import com.github.moxib.pomelo.logic.call.PgCallRepository;
import com.github.moxib.pomelo.logic.group.PgGroupRepository;
import com.github.moxib.pomelo.logic.chat.PgMessageRepository;
import com.github.moxib.pomelo.logic.shared.PgPoolFactory;
import com.github.moxib.pomelo.logic.call.RedisCallStateStore;
import com.github.moxib.pomelo.routing.SessionRouteTable;
import com.github.moxib.pomelo.llm.LlmClient;
import com.github.moxib.pomelo.llm.LlmClientFactory;
import com.github.moxib.pomelo.logic.admin.PgSystemConfigRepository;
import com.github.moxib.pomelo.logic.ai.RedisAiStateStore;
import com.github.moxib.pomelo.logic.shared.RedisFactory;
import com.github.moxib.pomelo.logic.ai.RedisStreamStateStore;
import com.github.moxib.pomelo.logic.media.ReloadableObjectPresigner;
import io.vertx.core.Future;
import io.vertx.core.VerticleBase;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonObject;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.function.Function;

/**
 * Logic-Server 主 Verticle。
 * 注册所有 EventBus consumer，负责将请求分发给对应的 Service。
 */
public class LogicVerticle extends VerticleBase {

  private static final Logger LOG = LoggerFactory.getLogger(LogicVerticle.class);

  private C2CService c2cService;
  private AckService ackService;
  private AuthService authService;
  private PullService pullService;
  private CtrlService ctrlService;
  private C2GService c2gService;
  private FriendService friendService;
  private GroupManagementService groupService;
  private GroupPullService groupPullService;
  private GroupAckService groupAckService;
  private UploadService uploadService;
  private ProfileService profileService;
  private CallService callService;
  private StreamService streamService;

  private final SnowflakeIdGenerator snowflake;
  private final MqTransport mqTransport;
  private final String groupPushTopic;

  public LogicVerticle(SnowflakeIdGenerator snowflake) {
    this(snowflake, null, null);
  }

  public LogicVerticle(SnowflakeIdGenerator snowflake, MqTransport mqTransport, String groupPushTopic) {
    this.snowflake = snowflake;
    this.mqTransport = mqTransport;
    this.groupPushTopic = groupPushTopic;
  }

  @Override
  public Future<?> start() {
    var dynamicConfig = new DynamicConfigService(vertx, new PgSystemConfigRepository(PgPoolFactory.get(vertx)));
    return RedisFactory.get(vertx).connect()
      .compose(v -> dynamicConfig.reloadFromDb()
        .recover(err -> {
          LOG.warn("加载动态配置表失败，回退默认配置: {}", err.getMessage());
          return Future.succeededFuture(Map.of());
        }))
      .compose(v -> {
        var messageRepo = new PgMessageRepository(vertx);
        var seqClient = new SeqClientService(vertx);

        PushRouter pushRouter = new PushRouter(vertx, mqTransport, groupPushTopic);

        var presigner = new ReloadableObjectPresigner(dynamicConfig.buildPresigner());
        var mediaUrlSigner = new MinioMediaUrlSigner(presigner);
        uploadService = new UploadService(presigner);

        ModerationRepository moderationRepo = new PgModerationRepository(PgPoolFactory.get(vertx));
        ContentFilter contentFilter = ContentFilter.fromConfig();
        ackService = new AckService(pushRouter, messageRepo);
        authService = new AuthService(vertx, moderationRepo);
        pullService = new PullService(messageRepo, mediaUrlSigner);
        ctrlService = new CtrlService();
        var groupRepo = new PgGroupRepository(vertx);
        var groupCtxCache = new GroupMemberContextCache(vertx, groupRepo);
        c2gService = new C2GService(pushRouter, groupRepo, groupCtxCache, seqClient, snowflake, mediaUrlSigner, contentFilter);
        friendService = new FriendService(vertx, pushRouter, mediaUrlSigner);
        groupService = new GroupManagementService(pushRouter, groupRepo, snowflake, messageRepo, mediaUrlSigner, groupCtxCache);
        groupPullService = new GroupPullService(groupRepo, messageRepo, mediaUrlSigner);
        groupAckService = new GroupAckService(groupRepo, messageRepo);
        profileService = new ProfileService(vertx, mediaUrlSigner);

        // LLM 流式回复：bot 白名单为空时通道自动关闭（C2C 不下发 stream_id，上行一律拒绝）
        var streamStateStore = new RedisStreamStateStore(RedisFactory.get(vertx));
        streamService = new StreamService(pushRouter, messageRepo, seqClient, snowflake,
          streamStateStore, dynamicConfig.effectiveStreamConfig());

        // 服务端 AI 代答：始终构造以支持运行期通过管理端热开启/切换模型
        var aiConfig = dynamicConfig.effectiveAiConfig();
        LlmClient initialLlm = aiConfig.usable() ? LlmClientFactory.create(vertx, aiConfig.toLlmSettings()) : null;
        var aiReplyService = new AiReplyService(vertx, aiConfig, initialLlm,
          pushRouter, messageRepo, seqClient, streamStateStore,
          new RedisAiStateStore(RedisFactory.get(vertx)),
          BotPresence.from(new SessionRouteTable(vertx)));
        if (aiReplyService.enabled()) {
          LOG.info("服务端 AI 代答已启用（format={}, 日配额={}, bot 离线时接管）",
            aiConfig.format(), aiConfig.dailyQuota());
        }
        c2cService = new C2CService(pushRouter, messageRepo, seqClient, snowflake, mediaUrlSigner,
          streamService, aiReplyService, contentFilter);

        // 音视频通话：token 签发 + 房间管理 + Redis 态 + 记录落库
        var livekitTokens = new LiveKitTokenService();
        var livekitRooms = new LiveKitRoomClient(vertx, livekitTokens);
        callService = new CallService(vertx, pushRouter, groupRepo,
          new PgCallRepository(vertx), new RedisCallStateStore(RedisFactory.get(vertx)),
          livekitTokens, livekitRooms, snowflake, messageRepo, seqClient);

        var bus = vertx.eventBus();
        bus.consumer(DynamicConfigService.RELOAD_EVENT_ADDRESS, (Message<JsonObject> msg) -> {
          String scope = msg.body() != null ? msg.body().getString("scope", "") : "";
          dynamicConfig.reloadFromDb().onSuccess(ignored -> {
            if (DynamicConfigService.SCOPE_OSS.equals(scope) || scope.isEmpty()) {
              presigner.reload(dynamicConfig.buildPresigner());
              LOG.info("OSS 预签名器已热更新");
            }
            if (DynamicConfigService.SCOPE_AI.equals(scope) || scope.isEmpty()) {
              streamService.reload(dynamicConfig.effectiveStreamConfig());
              AiConfig nextAi = dynamicConfig.effectiveAiConfig();
              LlmClient nextLlm = nextAi.usable() ? LlmClientFactory.create(vertx, nextAi.toLlmSettings()) : null;
              aiReplyService.reload(nextAi, nextLlm);
              LOG.info("AI 运行时配置已热更新: format={} usable={}", nextAi.format(), aiReplyService.enabled());
            }
          }).onFailure(err -> LOG.warn("热重载动态配置失败: {}", err.getMessage()));
        });
        bus.consumer("logic.c2c",     (Message<Buffer> msg) -> dispatch(msg, c2cService::process));
        bus.consumer("logic.ack",     (Message<Buffer> msg) -> dispatch(msg, ackService::process));
        bus.consumer("logic.auth",    (Message<Buffer> msg) -> dispatch(msg, authService::process));
        bus.consumer("logic.upload",  (Message<Buffer> msg) -> dispatch(msg, uploadService::process));
        bus.consumer("logic.profile", (Message<Buffer> msg) -> dispatch(msg, profileService::process));
        bus.consumer("logic.pull",    (Message<Buffer> msg) -> dispatch(msg, pullService::process));
        bus.consumer("logic.ctrl",    (Message<Buffer> msg) -> dispatch(msg, ctrlService::process));
        bus.consumer("logic.c2g",     (Message<Buffer> msg) -> dispatch(msg, c2gService::process));
        bus.consumer("logic.group",   (Message<Buffer> msg) -> dispatch(msg, groupService::process));
        bus.consumer("logic.gpull",   (Message<Buffer> msg) -> dispatch(msg, groupPullService::process));
        bus.consumer("logic.gack",    (Message<Buffer> msg) -> dispatch(msg, groupAckService::process));
        bus.consumer("logic.friend",  (Message<Buffer> msg) -> dispatch(msg, friendService::process));
        bus.consumer("logic.call",    (Message<Buffer> msg) -> dispatch(msg, callService::process));
        bus.consumer("logic.stream",  (Message<Buffer> msg) -> dispatch(msg, streamService::process));

        LOG.info("LogicVerticle 已启动，所有 EventBus consumer 注册完成");
        return Future.succeededFuture();
      });
  }

  /**
   * 通用分发：Buffer → ImMessage → Service → Buffer reply。
   * 用户身份由 gateway 从 AUTH_REQ token 自行解析，logic 响应不再携带内部字段。
   */
  private void dispatch(Message<Buffer> msg, Function<ImMessage, Future<ImMessage>> processor) {
    String traceId = TraceContext.extractTraceId(msg.headers());
    String headerUserId = msg.headers() != null ? msg.headers().get(TraceContext.HEADER_USER_ID) : null;
    String headerMsgId = msg.headers() != null ? msg.headers().get(TraceContext.HEADER_MESSAGE_ID) : null;
    Context otelCtx = TraceContext.extractOtelContext(msg.headers());
    try (Scope ignored = otelCtx.makeCurrent()) {
      ImMessage request = new ImMessage();
      // 跳过 4 字节长度前缀（encodeToWire 的格式）
      Buffer body = msg.body();
      request.readFromWire(body.getBuffer(4, body.length()));
      Map<String, String> vh = request.getVarHeaders();
      String userId = (headerUserId != null && !headerUserId.isBlank())
        ? headerUserId : (vh != null ? vh.get("userId") : null);
      String messageId = (headerMsgId != null && !headerMsgId.isBlank())
        ? headerMsgId : request.getMessageId();
      String resolvedTraceId = (traceId != null && !traceId.isBlank())
        ? traceId : TraceContext.currentOtelTraceId();
      TraceContext.runInIsolatedContext(resolvedTraceId, userId, messageId, () ->
        processor.apply(request).onComplete(ar -> {
          if (ar.succeeded()) {
            msg.reply(ar.result().encodeToWire());
          } else {
            LOG.error("Service 处理失败: {}", ar.cause().getMessage());
            msg.fail(500, ar.cause().getMessage());
          }
        }));
    } catch (Exception e) {
      TraceContext.runInIsolatedContext(traceId, headerUserId, headerMsgId, () -> LOG.error("消息解码失败", e));
      msg.fail(400, "Bad request: " + e.getMessage());
    }
  }

  @Override
  public Future<?> stop() {
    if (callService != null) {
      callService.stop();
    }
    return Future.succeededFuture();
  }
}
