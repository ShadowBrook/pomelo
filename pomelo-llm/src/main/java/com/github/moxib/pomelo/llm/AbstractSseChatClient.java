package com.github.moxib.pomelo.llm;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 流式对话客户端骨架：把「发请求 → 读 SSE → 解析成增量」的公共部分收口，
 * 子类只声明协议差异（端点路径、请求体、鉴权头、事件解析器）。
 * <p>
 * 终态保证：onFinished / onError 恰触发一次——流正常结束、解析到 done、
 * 网络异常、HTTP 非 200、看门狗超时任一先到者生效，其余忽略并释放连接。
 */
public abstract class AbstractSseChatClient implements LlmClient {

  private static final Logger LOG = LoggerFactory.getLogger(AbstractSseChatClient.class);

  /** 整条流的最长存活时间：模型卡住/连接半开时兜底，避免会话永久 pending */
  public static final long STREAM_TIMEOUT_MS = 180_000;

  protected final Vertx vertx;
  protected final String baseUrl;
  protected final String apiKey;
  protected final String model;
  protected final String systemPrompt;
  private final HttpClient http;

  protected AbstractSseChatClient(Vertx vertx, String baseUrl, String apiKey,
                                  String model, String systemPrompt) {
    this.vertx = vertx;
    this.baseUrl = stripTrailingSlash(baseUrl);
    this.apiKey = apiKey;
    this.model = model;
    this.systemPrompt = systemPrompt;
    this.http = vertx.createHttpClient(new HttpClientOptions()
      .setIdleTimeout(300)
      .setConnectTimeout(10_000));
  }

  /** 协议端点路径，拼在 baseUrl 之后（如 /chat/completions 或 /messages） */
  protected abstract String endpointPath();

  protected abstract JsonObject requestBody(List<LlmMessage> history, String userText);

  protected abstract Map<String, String> requestHeaders();

  protected abstract StreamParser parser();

  @Override
  public void stream(List<LlmMessage> history, String userText, Listener listener) {
    AtomicBoolean finished = new AtomicBoolean(false);
    AtomicReference<HttpClientRequest> activeRequest = new AtomicReference<>();
    long watchdog = vertx.setTimer(STREAM_TIMEOUT_MS, t -> {
      if (finished.compareAndSet(false, true)) {
        LOG.warn("流式请求超时（{}ms）: {}", STREAM_TIMEOUT_MS, baseUrl + endpointPath());
        // 只回调不中止时，供应商持续发心跳会让连接永不释放、解析缓冲继续增长
        abort(activeRequest.get());
        listener.onError(new StreamAbortedException("模型响应超时"));
      }
    });
    // 终态收口：先到者生效并取消看门狗，后续事件全部忽略
    Runnable settle = () -> {
      if (finished.compareAndSet(false, true)) {
        vertx.cancelTimer(watchdog);
      }
    };

    URI uri;
    try {
      uri = URI.create(baseUrl + endpointPath());
    } catch (RuntimeException e) {
      settle.run();
      listener.onError(new IllegalArgumentException("ai.baseUrl 非法: " + baseUrl, e));
      return;
    }
    boolean ssl = "https".equalsIgnoreCase(uri.getScheme());
    int port = uri.getPort() != -1 ? uri.getPort() : (ssl ? 443 : 80);
    String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();

    RequestOptions options = new RequestOptions()
      .setMethod(HttpMethod.POST)
      .setHost(uri.getHost())
      .setPort(port)
      .setSsl(ssl)
      .setURI(path);

    StreamParser streamParser = parser();
    SseParser sse = new SseParser((event, data) -> {
      if (finished.get()) {
        return;
      }
      StreamParser.Result result = streamParser.onEvent(event, data);
      if (result.truncated()) {
        settle.run();
        abort(activeRequest.get());
        listener.onError(new StreamAbortedException("模型输出被截断: " + result.error()));
        return;
      }
      if (result.error() != null) {
        settle.run();
        abort(activeRequest.get());
        listener.onError(new IllegalStateException("模型返回错误: " + result.error()));
        return;
      }
      for (StreamParser.Delta d : result.deltas()) {
        listener.onDelta(d.kind(), d.text());
      }
      if (result.done()) {
        settle.run();
        listener.onFinished();
      }
    });

    Buffer body = Buffer.buffer(requestBody(history, userText).encode());
    http.request(options)
      .onFailure(e -> {
        settle.run();
        listener.onError(e);
      })
      .onSuccess(req -> {
        activeRequest.set(req);
        if (finished.get()) {
          // 看门狗先到：请求此时才创建，不能再发出去
          abort(req);
          return;
        }
        req.putHeader("Content-Type", "application/json")
          .putHeader("Accept", "text/event-stream");
        requestHeaders().forEach(req::putHeader);
        req.send(body)
          .onFailure(e -> {
            settle.run();
            listener.onError(e);
          })
          .onSuccess(resp -> handleResponse(resp, sse, listener, finished, watchdog));
      });
  }

  private void handleResponse(HttpClientResponse resp, SseParser sse, Listener listener,
                              AtomicBoolean finished, long watchdog) {
    if (resp.statusCode() != 200) {
      resp.body().onComplete(ar -> {
        if (finished.compareAndSet(false, true)) {
          vertx.cancelTimer(watchdog);
          String detail = ar.succeeded() ? ar.result().toString() : "";
          listener.onError(new IllegalStateException("HTTP " + resp.statusCode() + " " + detail));
        }
      });
      return;
    }
    resp.handler(sse::accept);
    resp.exceptionHandler(e -> {
      if (finished.compareAndSet(false, true)) {
        vertx.cancelTimer(watchdog);
        listener.onError(e);
      }
    });
    resp.endHandler(v -> {
      // 连接关闭前没收到 [DONE] / message_stop / 终态 finish_reason：
      // 说明流被截断，不能当作正常完成把半截回答落库
      if (finished.compareAndSet(false, true)) {
        vertx.cancelTimer(watchdog);
        listener.onError(new StreamAbortedException("模型流在结束标记前中断"));
      }
    });
  }

  private static void abort(HttpClientRequest req) {
    if (req == null) {
      return;
    }
    try {
      req.reset();
    } catch (RuntimeException e) {
      LOG.debug("中止模型请求失败: {}", e.getMessage());
    }
  }

  @Override
  public void close() {
    http.close();
  }

  private static String stripTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
