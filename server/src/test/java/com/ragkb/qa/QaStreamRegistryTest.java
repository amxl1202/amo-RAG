package com.ragkb.qa;

import com.ragkb.auth.AuthPrincipal;
import com.ragkb.common.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.time.Clock;
import java.time.Instant;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 流式事件缓冲。
 *
 * 这层的价值全在"断线之后还能补到 final"这一个场景上,所以用例围绕
 * id 递增、增量补齐、关键事件不被上限挤掉三件事。
 */
class QaStreamRegistryTest {

    private final QaStreamRegistry registry = new QaStreamRegistry();
    private final AuthPrincipal owner = new AuthPrincipal(7L, "owner", "USER", 1L);

    @Test
    @DisplayName("事件 id 从 1 开始递增,客户端靠它做 Last-Event-ID")
    void idsAreMonotonic() {
        String streamId = registry.open(owner);

        assertThat(registry.append(streamId, "open", "{}").id()).isEqualTo(1);
        assertThat(registry.append(streamId, "delta", "{}").id()).isEqualTo(2);
        assertThat(registry.append(streamId, "final", "{}").id()).isEqualTo(3);
    }

    @Test
    @DisplayName("重连只补 lastEventId 之后的事件")
    void sinceReturnsOnlyMissedEvents() {
        String streamId = registry.open(owner);
        registry.append(streamId, "open", "o");
        registry.append(streamId, "delta", "d1");
        registry.append(streamId, "delta", "d2");
        registry.append(streamId, "final", "f");

        List<QaStreamRegistry.Event> missed = registry.replay(streamId, owner, 2).events();

        assertThat(missed).extracting(QaStreamRegistry.Event::name)
                .containsExactly("delta", "final");
        assertThat(missed).extracting(QaStreamRegistry.Event::id).containsExactly(3L, 4L);
    }

    @Test
    @DisplayName("流结束后缓冲仍在,重连能拿到 final")
    void finishedStreamStillReplayable() {
        String streamId = registry.open(owner);
        registry.append(streamId, "delta", "d");
        registry.append(streamId, "final", "f");
        registry.finish(streamId);

        QaStreamRegistry.Replay replay = registry.replay(streamId, owner, 0);
        assertThat(replay.finished()).isTrue();
        assertThat(replay.events()).hasSize(2);
    }

    @Test
    @DisplayName("未知流 ID 返回 404")
    void unknownStreamIsNotFound() {
        assertThatThrownBy(() -> registry.replay("not-exists", owner, 0))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(404));
        assertThat(registry.append("not-exists", "delta", "{}")).isNull();
    }

    @Test
    @DisplayName("增量超过上限时,final 依然保留 —— 用户真正要的是它")
    void keyEventSurvivesCap() {
        String streamId = registry.open(owner);
        for (int i = 0; i < 2100; i++) {
            registry.append(streamId, "delta", "x");
        }
        registry.append(streamId, "final", "定稿");

        List<QaStreamRegistry.Event> all = registry.replay(streamId, owner, 0).events();

        assertThat(all.size()).isLessThanOrEqualTo(2001);
        assertThat(all.get(all.size() - 1).name()).isEqualTo("final");
        assertThat(all.get(all.size() - 1).data()).isEqualTo("定稿");
    }

    @Test
    @DisplayName("同租户其它用户与其它租户均不能续传")
    void replayRequiresOriginalUserAndTenant() {
        String streamId = registry.open(owner);
        registry.append(streamId, "final", "私有答案");
        for (AuthPrincipal other : List.of(
                new AuthPrincipal(8L, "other", "USER", owner.tenantId()),
                new AuthPrincipal(owner.userId(), "owner", "USER", 2L))) {
            assertThatThrownBy(() -> registry.replay(streamId, other, 0))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(404));
        }
        assertThat(registry.replay(streamId, owner, 0).events()).hasSize(1);
    }

    @Test
    @DisplayName("任务仍在生成时可补增量,结束后可继续补定稿")
    void replayWhileRunningThenAfterCompletion() {
        String streamId = registry.open(owner);
        registry.append(streamId, "open", "{}");
        registry.append(streamId, "delta", "半句");
        QaStreamRegistry.Replay running = registry.replay(streamId, owner, 1);
        assertThat(running.finished()).isFalse();
        assertThat(running.events()).extracting(QaStreamRegistry.Event::name).containsExactly("delta");
        registry.append(streamId, "final", "定稿");
        registry.finish(streamId);
        QaStreamRegistry.Replay finished = registry.replay(streamId, owner, 2);
        assertThat(finished.finished()).isTrue();
        assertThat(finished.events()).extracting(QaStreamRegistry.Event::name).containsExactly("final");
        assertThat(registry.append(streamId, "delta", "late")).isNull();
    }

    @Test
    void capacityRejectsNewStreamsAndScheduledCleanupReleasesSlots() {
        Clock clock = mock(Clock.class);
        Instant now = Instant.parse("2026-10-21T10:00:00Z");
        when(clock.instant()).thenReturn(now);
        QaStreamRegistry limited = new QaStreamRegistry(clock, 1);
        String id = limited.open(owner);
        limited.finish(id);
        assertThatThrownBy(() -> limited.open(owner))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(503));

        when(clock.instant()).thenReturn(now.plus(Duration.ofMinutes(5)));
        limited.pruneExpired();
        assertThat(limited.size()).isZero();
        assertThat(limited.open(owner)).isNotEqualTo(id);
    }

    @Test
    void expiredStreamCannotBeRevivedByLateEventsOrFinish() {
        Clock clock = mock(Clock.class);
        Instant now = Instant.parse("2026-10-21T10:00:00Z");
        when(clock.instant()).thenReturn(now);
        QaStreamRegistry limited = new QaStreamRegistry(clock, 1);
        String id = limited.open(owner);
        when(clock.instant()).thenReturn(now.plus(Duration.ofMinutes(5)));
        assertThat(limited.append(id, "final", "过期内容")).isNull();
        limited.finish(id);
        assertThatThrownBy(() -> limited.replay(id, owner, 0))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(404));
    }
}
