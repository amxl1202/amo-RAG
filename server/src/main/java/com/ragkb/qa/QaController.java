package com.ragkb.qa;

import com.ragkb.auth.AuthPrincipal;
import com.ragkb.common.ApiException;
import com.ragkb.common.ApiResponse;
import com.ragkb.generation.EvidenceEvaluator;
import jakarta.validation.Valid;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 问答接口。
 *
 * 这一层只做协议转换:请求体 → service → 响应体。编排逻辑全在 {@link QaService},
 * 因为跑批工具也要走同一套编排 —— 如果编排写在 controller 里,评估就会漏掉真实链路。
 */
@RestController
@RequestMapping("/api/qa")
@Slf4j
public class QaController {

    /** 一次流式问答的最长挂起时间:生成 + 自检常态几秒,180 秒是兜底而非预期。 */
    private static final long STREAM_TIMEOUT_MILLIS = 180_000L;

    private static final tools.jackson.databind.json.JsonMapper MAPPER =
            tools.jackson.databind.json.JsonMapper.builder().build();

    private final QaService qaService;
    private final QaStreamRegistry streamRegistry;
    private final java.util.concurrent.ExecutorService streamExecutor;
    private final com.ragkb.metrics.QaRecordService recordService;

    public QaController(QaService qaService, QaStreamRegistry streamRegistry,
                        @org.springframework.beans.factory.annotation.Qualifier("qaStreamExecutor")
                        java.util.concurrent.ExecutorService streamExecutor,
                        com.ragkb.metrics.QaRecordService recordService) {
        this.qaService = qaService;
        this.streamRegistry = streamRegistry;
        this.streamExecutor = streamExecutor;
        this.recordService = recordService;
    }

    /**
     * 流式提问(SSE)。
     *
     * <h2>事件协议</h2>
     * <pre>
     * event: open   data: {"streamId":"..."}          建立连接,给出可续传的流 ID
     * event: delta  data: {"text":"增量"}              生成中的增量(未定稿)
     * event: final  data: {完整 QaResponse}            自检后的定稿答案与引用
     * event: error  data: {"message":"...","retryable":true}
     * </pre>
     *
     * <p>这些事件都用 {@code id:} 编号,客户端断线后带 {@code lastEventId} 调
     * {@code GET /api/qa/stream/{streamId}} 补齐。之所以 delta 与 final 都推:
     * 生成几秒、自检还要一两秒,只推定稿等于放弃流式的意义;而只推 delta 又会让
     * "被删掉的句子"留在屏幕上 —— 两段式是唯一同时满足体感与可溯源的折中。
     */
    @PostMapping("/stream")
    public SseEmitter stream(@Valid @RequestBody QaRequest request,
                             @AuthenticationPrincipal AuthPrincipal principal) {
        long tenantId = principal.tenantId();
        String streamId = streamRegistry.open(principal);
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MILLIS);
        AtomicBoolean connected = new AtomicBoolean(true);
        // 连接的生命周期与问答任务独立:断线后仍完成这次生成、自检及埋点。
        emitter.onCompletion(() -> connected.set(false));
        emitter.onTimeout(() -> connected.set(false));
        emitter.onError(error -> connected.set(false));
        try {
            streamExecutor.submit(() -> runStream(streamId, request.question(), tenantId, emitter, connected));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            streamRegistry.finish(streamId);
            throw new ApiException(503, "问答服务暂时不可用，请稍后再试");
        }
        return emitter;
    }

    /**
     * 断线续传:补齐 {@code lastEventId} 之后的事件。
     *
     * <p>如果原流还在进行,补完历史后会再发一个 {@code replay-end} 事件并关闭连接 ——
     * 本实现不支持"接管进行中的流"(见 {@link QaStreamRegistry} 的类注释),
     * 客户端据此继续请求同一条流。
     */
    @GetMapping("/stream/{streamId}")
    public SseEmitter resume(@PathVariable String streamId,
                             @RequestParam(defaultValue = "0") long lastEventId,
                             @AuthenticationPrincipal AuthPrincipal principal) {
        // 在创建 SSE 响应前检查归属,保证越权请求得到正常的 HTTP 404。
        QaStreamRegistry.Replay replay = streamRegistry.replay(streamId, principal, lastEventId);
        SseEmitter emitter = new SseEmitter(30_000L);
        streamExecutor.submit(() -> {
            try {
                for (QaStreamRegistry.Event event : replay.events()) {
                    emitter.send(toSse(event));
                }
                if (!replay.finished()) {
                    emitter.send(SseEmitter.event().name("replay-end")
                            .data(json(java.util.Map.of("streamId", streamId))));
                }
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    /** 真正跑一次问答并推送事件。全程单线程写 emitter,不需要额外同步。 */
    void runStream(String streamId, String question, long tenantId, SseEmitter emitter,
                   AtomicBoolean connected) {
        QaAnswer answer = null;
        try {
            send(emitter, connected, streamId, "open", java.util.Map.of("streamId", streamId));
            answer = qaService.ask(question, tenantId, delta ->
                    send(emitter, connected, streamId, "delta", java.util.Map.of("text", delta)));
            if (answer.status() == QaAnswer.Status.FAILED) {
                send(emitter, connected, streamId, "error",
                        java.util.Map.of("message", failureMessage(answer), "retryable", answer.retryable()));
            } else {
                send(emitter, connected, streamId, "final", QaResponse.from(answer));
            }
        } catch (com.ragkb.generation.ChatException e) {
            send(emitter, connected, streamId, "error",
                    java.util.Map.of("message", "生成失败,请稍后重试", "retryable", e.retryable()));
        } catch (RuntimeException e) {
            log.error("qa stream failed: id={}", streamId, e);
            send(emitter, connected, streamId, "error",
                    java.util.Map.of("message", "生成失败,请重试", "retryable", true));
        } finally {
            streamRegistry.finish(streamId);
            if (answer != null) {
                // 定稿发送失败也计入断线会话;仍只写一次模型调用记录。
                recordService.recordAsync(question, answer, tenantId, !connected.get());
            }
            if (connected.get()) {
                emitter.complete();
            }
        }
    }

    /**
     * 先写缓冲、再推给当前连接。
     *
     * <p>顺序不能反:先推后写的话,推完到写缓冲之间如果客户端断了,
     * 重连就补不到这条事件 —— 而那恰恰是最需要补的 {@code final}。
     */
    private void send(SseEmitter emitter, AtomicBoolean connected, String streamId, String name, Object payload) {
        QaStreamRegistry.Event event = streamRegistry.append(streamId, name, json(payload));
        if (event == null || !connected.get()) {
            return;
        }
        try {
            emitter.send(toSse(event));
        } catch (java.io.IOException | IllegalStateException e) {
            // 断开的连接停止推送,事件仍写入缓冲;重连可取得完整定稿。
            connected.set(false);
        }
    }

    private static SseEmitter.SseEventBuilder toSse(QaStreamRegistry.Event event) {
        return SseEmitter.event().id(String.valueOf(event.id())).name(event.name()).data(event.data());
    }

    private static String json(Object payload) {
        return MAPPER.writeValueAsString(payload);
    }

    @PostMapping
    public ApiResponse<QaResponse> ask(@Valid @RequestBody QaRequest request,
                                       @AuthenticationPrincipal AuthPrincipal principal) {
        long tenantId = principal.tenantId();
        QaAnswer answer = qaService.ask(request.question(), tenantId);
        // 埋点放在这里而不是 QaService 里:评估跑批直接调 service,不该把 59 条固定用例
        // 混进线上流量,否则"线上拒答率"和"评估拒答率"再也分不开
        recordService.recordAsync(request.question(), answer, tenantId);
        if (answer.status() == QaAnswer.Status.FAILED) {
            throw new ApiException(503, failureMessage(answer));
        }
        return ApiResponse.ok(QaResponse.from(answer));
    }

    private static String failureMessage(QaAnswer answer) {
        return answer.reason() == EvidenceEvaluator.Reason.CHECK_UNAVAILABLE
                ? "答案校验暂时不可用，未能生成定稿"
                : "问答服务暂时不可用，请稍后再试";
    }
}
