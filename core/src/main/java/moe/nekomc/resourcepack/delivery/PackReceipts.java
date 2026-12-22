package moe.nekomc.resourcepack.delivery;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import moe.nekomc.resourcepack.api.PackStatus;

/** 同一连接的请求、回执和超时均由玩家线程执行，重载保留在途轮次。 */
public final class PackReceipts {
    public static final int TIMEOUT_TICKS = 240;
    public static final String RECONNECT = "必装资源包同步超时，请重新连接服务器。";
    private final ConcurrentHashMap<UUID, Attempt> attempts = new ConcurrentHashMap<>();

    public record Route(BooleanSupplier valid, Runnable pop, Consumer<Runnable> later, Runnable reconnect) {}

    private record Request(Attempt next, Route route, Runnable push) {}

    public static final class Attempt {
        private final Object connection;
        private final PackTarget publication;
        private final String sha1;
        private volatile boolean awaiting = true;
        private volatile Request queued;
        private volatile int ambiguousTerminals;
        private volatile boolean withdrawn;

        private Attempt(Object connection, PackTarget publication, String sha1) {
            this.connection = connection;
            this.publication = publication;
            this.sha1 = sha1;
        }

        public String sha1() { return sha1; }
    }

    public void send(UUID id, Object connection, PackTarget publication, String sha1, Route route, Runnable push) {
        submit(id, connection, new Request(new Attempt(connection, publication, sha1), route, push));
    }

    public void withdraw(UUID id, Object connection, Route route) {
        submit(id, connection, new Request(null, route, null));
    }

    private void submit(UUID id, Object connection, Request request) {
        Attempt old = attempts.get(id);
        if (old != null && old.connection != connection) old = null;
        if (old != null && old.awaiting) {
            // 协议只回传通道 UUID。只保留最新目标，连续替换不能延长等待期限。
            boolean first = old.queued == null;
            old.queued = request;
            Attempt waiting = old;
            if (first) request.route.later.accept(() -> timeout(id, waiting));
            return;
        }
        dispatch(id, old, request);
    }

    private void dispatch(UUID id, Attempt old, Request request) {
        if (!request.route.valid.getAsBoolean()) return;
        if (request.next == null) {
            request.route.pop.run();
            if (old != null && !old.withdrawn) attempts.remove(id, old);
            return;
        }
        if (old != null && old.withdrawn) {
            if (request.route.reconnect != null) {
                attempts.remove(id, old);
                request.route.reconnect.run();
                return;
            }
            request.next.ambiguousTerminals = old.ambiguousTerminals + 1;
        } else if (old != null) {
            request.route.pop.run();
        }
        attempts.put(id, request.next);
        request.push.run();
    }

    private void timeout(UUID id, Attempt waiting) {
        Request request = waiting.queued;
        if (attempts.get(id) != waiting || request == null) return;
        waiting.queued = null;
        if (!request.route.valid.getAsBoolean()) return;
        waiting.awaiting = false;
        if (request.route.reconnect != null) {
            request.route.reconnect.run();
        } else {
            // 旧包尚未结束，同一 UUID 的终态可能乱序到达，不能按先后猜测归属。
            int unresolved = Math.max(1, waiting.ambiguousTerminals);
            if (request.next == null) {
                // 撤包只移除客户端资源，已在途的回执仍属于这条连接。
                waiting.withdrawn = true;
                waiting.ambiguousTerminals = unresolved;
            } else {
                request.next.ambiguousTerminals = unresolved + 1;
            }
            dispatch(id, waiting, request);
        }
    }

    public Attempt receive(UUID id, Object connection, PackTarget publication, PackStatus status) {
        Attempt attempt = attempts.get(id);
        if (attempt == null || attempt.connection != connection) return null;
        if (!attempt.awaiting && !attempt.withdrawn) return null;
        Request queued = attempt.queued;
        boolean ambiguous = attempt.ambiguousTerminals > 0;
        if (ambiguous) {
            if (status == PackStatus.PENDING) return null;
            attempt.ambiguousTerminals--;
            if (attempt.ambiguousTerminals > 0) return null;
            if (attempt.withdrawn) {
                attempts.remove(id, attempt);
                return null;
            }
        }
        if (attempt.withdrawn) return null;
        if (status != PackStatus.PENDING) {
            attempt.awaiting = false;
            if (queued != null) {
                attempt.queued = null;
                dispatch(id, attempt, queued);
                return null;
            }
        }
        return !ambiguous && queued == null && status != null && attempt.publication == publication ? attempt : null;
    }

    public static boolean mustDisconnect(boolean required, PackStatus status) {
        return required && (status == PackStatus.DECLINED || status == PackStatus.FAILED || status == PackStatus.INVALID_URL);
    }

    /** 延迟断开必须仍对应同一次推送，包括同摘要手动重推。 */
    public boolean current(UUID id, Object connection, PackTarget publication, Attempt attempt) {
        return attempt != null && attempts.get(id) == attempt && attempt.connection == connection
                && !attempt.withdrawn && attempt.publication == publication && attempt.queued == null;
    }

    public boolean sent(UUID id, Object connection, PackTarget publication) {
        Attempt attempt = attempts.get(id);
        if (attempt == null || attempt.connection != connection || attempt.withdrawn) return false;
        Request queued = attempt.queued;
        Attempt target = queued == null ? attempt : queued.next;
        return target != null && target.publication == publication;
    }

    public void quit(UUID id) {
        attempts.remove(id);
    }
}
