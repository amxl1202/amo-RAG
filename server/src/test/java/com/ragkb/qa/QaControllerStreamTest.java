package com.ragkb.qa;

import com.ragkb.auth.AuthPrincipal;
import com.ragkb.common.ApiException;
import com.ragkb.generation.EvidenceEvaluator;
import com.ragkb.metrics.QaRecordService;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class QaControllerStreamTest {

    @Test
    void disconnectedEmitterDoesNotInterruptGenerationOrLoseFinal() throws IOException {
        AuthPrincipal owner = new AuthPrincipal(3L, "tester", "USER", 2L);
        QaStreamRegistry registry = new QaStreamRegistry();
        String streamId = registry.open(owner);
        QaService qaService = mock(QaService.class);
        QaRecordService records = mock(QaRecordService.class);
        QaController controller = new QaController(qaService, registry, mock(ExecutorService.class), records);
        SseEmitter emitter = mock(SseEmitter.class);
        doNothing().doThrow(new IOException("connection reset"))
                .when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        QaAnswer answer = new QaAnswer("问题", QaAnswer.Status.REFUSED, "材料中未提及", List.of(),
                new EvidenceEvaluator.Gate(true, EvidenceEvaluator.Reason.NO_HITS, 0, 0),
                null, List.of(), 0, 0, false, 0, 0, 0, 0, 0, 0, null, false);
        when(qaService.ask(eq("问题"), eq(owner.tenantId()), any())).thenAnswer(invocation -> {
            Consumer<String> delta = invocation.getArgument(2);
            delta.accept("候选");
            delta.accept("答案");
            return answer;
        });

        controller.runStream(streamId, "问题", owner.tenantId(), emitter, new AtomicBoolean(true));

        QaStreamRegistry.Replay replay = registry.replay(streamId, owner, 1);
        assertThat(replay.finished()).isTrue();
        assertThat(replay.events()).extracting(QaStreamRegistry.Event::name)
                .containsExactly("delta", "delta", "final");
        assertThat(replay.events().getLast().data()).contains("REFUSED");
        verify(emitter, times(2)).send(any(SseEmitter.SseEventBuilder.class));
        verify(records).recordAsync("问题", answer, owner.tenantId(), true);
        verify(qaService, times(1)).ask(eq("问题"), eq(owner.tenantId()), any());
    }

    @Test
    void failedSelfCheckHasSameMessageInBothProtocols() {
        AuthPrincipal owner = new AuthPrincipal(3L, "tester", "USER", 2L);
        QaStreamRegistry registry = new QaStreamRegistry();
        String streamId = registry.open(owner);
        QaService qaService = mock(QaService.class);
        QaController controller = new QaController(qaService, registry,
                mock(ExecutorService.class), mock(QaRecordService.class));
        var verdict = new EvidenceEvaluator.Verdict(false, EvidenceEvaluator.Reason.CHECK_UNAVAILABLE, "",
                0, 0, true, java.util.Set.of(), 10, 4, true,
                new EvidenceEvaluator.CheckStats(2, 2, 0));
        QaAnswer answer = new QaAnswer("问题", QaAnswer.Status.FAILED, "", List.of(),
                new EvidenceEvaluator.Gate(false, EvidenceEvaluator.Reason.NONE, 0.8, 0.5),
                verdict, List.of(), 1, 1, false, 10, 4, 10, 4, 1, 2, "model", true);
        when(qaService.ask("问题", owner.tenantId())).thenReturn(answer);
        when(qaService.ask(eq("问题"), eq(owner.tenantId()), any())).thenReturn(answer);
        String message = "答案校验暂时不可用，未能生成定稿";
        assertThatThrownBy(() -> controller.ask(new QaRequest("问题"), owner))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(503);
                    assertThat(e.getMessage()).isEqualTo(message);
                });
        controller.runStream(streamId, "问题", owner.tenantId(), mock(SseEmitter.class), new AtomicBoolean(true));
        assertThat(registry.replay(streamId, owner, 1).events()).singleElement()
                .satisfies(event -> {
                    assertThat(event.name()).isEqualTo("error");
                    assertThat(event.data()).contains(message, "\"retryable\":true");
                });
    }
}
