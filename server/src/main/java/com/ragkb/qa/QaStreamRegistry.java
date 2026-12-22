package com.ragkb.qa;

import com.ragkb.auth.AuthPrincipal;
import com.ragkb.common.ApiException;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 流式问答的事件缓冲:让断线重连能补齐错过的事件。
 *
 * <h2>为什么需要它</h2>
 * 一次问答要跑几秒(生成 + 自检),期间网络抖一下、浏览器切个后台,连接就可能断。
 * 断了之后服务端那次调用其实已经产生结果 —— 没有缓冲,这份结果就白扔了,
 * 用户还得再等一遍。缓冲 5 分钟让客户端能带着 {@code lastEventId} 回来取。
 *
 * <h2>为什么是"补历史"而不是"接管进行中的流"</h2>
 * 接管需要把"正在写事件的线程"与"新连接"解耦(发布订阅),而本项目一次问答
 * 只有一个写者、只有几秒 —— 为此引入消息总线不划算。所以语义定死为:
 * <b>重连补齐已发生的事件,若原流仍在进行,客户端会收到 {@code replay-end} 并继续请求同一条流。</b>
 * 这个限制写在类注释里,而不是留给调用方猜。
 *
 * <h2>缓冲为什么要有上限</h2>
 * 增量事件可能有上千条。{"最多存 2000 条 + 关键事件始终保留"} 的规则保证:
 * 极端长答案下内存不失控,而用户真正需要的那条 {@code final} 一定还在。
 */
@Component
public class QaStreamRegistry {

    /**
     * 缓冲保留时长。
     *
     * <p>两个约束同时要满足:必须 ≥ SSE 超时(180 秒),否则"生成还没结束、缓冲先过期";
     * 又不能太长,否则内存里留着大量已完成的流。取 5 分钟,并按<b>最后一次写入</b>续期 ——
     * 从创建时刻起算的话,一次长生成会在中途把自己的缓冲判死。
     */
    private static final Duration TTL = Duration.ofMinutes(5);

    /** 单个流最多保留多少个增量事件。 */
    private static final int MAX_EVENTS = 2000;

    private static final int MAX_STREAMS = 256;

    private final Map<String, Buffer> buffers = new HashMap<>();
    private final Clock clock;
    private final int maxStreams;

    public QaStreamRegistry() {
        this(Clock.systemUTC(), MAX_STREAMS);
    }

    QaStreamRegistry(Clock clock, int maxStreams) {
        this.clock = clock;
        this.maxStreams = maxStreams;
    }

    /**
     * @param id   事件序号,从 1 开始,单调递增 —— 客户端的 Last-Event-ID 就是它
     * @param name SSE 事件名(open / delta / final / error)
     * @param data 已经序列化好的 JSON
     */
    public record Event(long id, String name, String data) {
    }

    /** 事件与结束状态在同一把锁内读取,避免最后一条事件恰好写入时漏掉定稿。 */
    public record Replay(List<Event> events, boolean finished) {
    }

    /** 开一条新流,返回流 ID(客户端用它重连)。 */
    public synchronized String open(AuthPrincipal principal) {
        pruneExpired();
        if (buffers.size() >= maxStreams) {
            throw new ApiException(503, "问答流缓冲已满，请稍后再试");
        }
        String streamId = UUID.randomUUID().toString();
        buffers.put(streamId, new Buffer(principal.userId(), principal.tenantId(), clock.instant()));
        return streamId;
    }

    /** 缓冲缺失、过期或流已结束时返回 null;发送端不得绕过缓冲直接推送。 */
    public synchronized Event append(String streamId, String name, String data) {
        Buffer buffer = activeBuffer(streamId);
        return buffer == null ? null : buffer.append(name, data, clock.instant());
    }

    /** 仅创建该流的用户可读取;未知、过期或越权的 ID 统一返回 404。 */
    public synchronized Replay replay(String streamId, AuthPrincipal principal, long lastEventId) {
        if (lastEventId < 0) {
            throw ApiException.badRequest("lastEventId 不能为负数");
        }
        Buffer buffer = activeBuffer(streamId);
        if (buffer == null || !buffer.belongsTo(principal)) {
            throw ApiException.notFound("问答流不存在或已过期");
        }
        return buffer.replay(lastEventId);
    }

    /** 标记该流已结束。缓冲仍保留到 TTL,以便客户端重连取结果。 */
    public synchronized void finish(String streamId) {
        Buffer buffer = activeBuffer(streamId);
        if (buffer != null) {
            buffer.finish(clock.instant());
        }
    }

    /** 仅供测试与排查:当前缓冲条数。 */
    synchronized int size() {
        return buffers.size();
    }

    @Scheduled(fixedDelay = 60_000)
    synchronized void pruneExpired() {
        Instant deadline = clock.instant().minus(TTL);
        buffers.entrySet().removeIf(entry -> entry.getValue().isExpired(deadline));
    }

    private Buffer activeBuffer(String streamId) {
        Buffer buffer = buffers.get(streamId);
        if (buffer != null && buffer.isExpired(clock.instant().minus(TTL))) {
            buffers.remove(streamId);
            return null;
        }
        return buffer;
    }

    /** 容量很小,用 registry 的锁保证过期清理、追加和快照不会相互穿插。 */
    private static final class Buffer {

        private final long userId;
        private final long tenantId;
        private final List<Event> events = new ArrayList<>();
        /** 最后一次写入时刻。TTL 从这里起算,而不是创建时刻。 */
        private Instant lastWriteAt;
        private long nextId = 1;
        private boolean finished;

        private Buffer(long userId, long tenantId, Instant now) {
            this.userId = userId;
            this.tenantId = tenantId;
            this.lastWriteAt = now;
        }

        boolean belongsTo(AuthPrincipal principal) {
            return userId == principal.userId() && tenantId == principal.tenantId();
        }

        Event append(String name, String data, Instant now) {
            if (finished) {
                return null;
            }
            lastWriteAt = now;
            Event event = new Event(nextId++, name, data);
            boolean isKeyEvent = "final".equals(name) || "error".equals(name);
            if (events.size() < MAX_EVENTS || isKeyEvent) {
                events.add(event);
            }
            return event;
        }

        Replay replay(long lastEventId) {
            return new Replay(events.stream().filter(event -> event.id() > lastEventId).toList(), finished);
        }

        void finish(Instant now) {
            if (!finished) {
                finished = true;
                lastWriteAt = now;
            }
        }

        boolean isExpired(Instant deadline) {
            return !lastWriteAt.isAfter(deadline);
        }
    }
}
