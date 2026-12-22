package moe.nekomc.resourcepack.delivery;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import moe.nekomc.resourcepack.api.PackStatus;

/** 每条连接由玩家线程串行驱动。重载保留在途记录，重连才清除不确定性。 */
public final class PackReceipts {
    private final ConcurrentHashMap<UUID, Attempt> attempts = new ConcurrentHashMap<>();

    public static final class Attempt {
        private final Object connection;
        private final PackTarget publication;
        private final String sha1;
        private final boolean isolated;
        private boolean awaiting;

        private Attempt(Object connection, PackTarget publication, String sha1, boolean isolated) {
            this.connection = connection;
            this.publication = publication;
            this.sha1 = sha1;
            this.isolated = isolated;
            this.awaiting = publication != null;
        }

        public String sha1() { return sha1; }
        public boolean isolated() { return isolated; }
    }

    /** 协议只回传通道 UUID。打断未结束的轮次后，后续回执无法证明属于哪个包。 */
    public Attempt send(UUID id, Object connection, PackTarget publication, String sha1, Runnable pop, Runnable push) {
        Attempt old = attempts.get(id);
        boolean same = old != null && old.connection == connection;
        boolean interrupted = same && old.awaiting;
        Attempt next = new Attempt(connection, publication, sha1, interrupted || same && old.isolated);
        if (interrupted) pop.run();
        attempts.put(id, next);
        push.run();
        return next;
    }

    public void withdraw(UUID id, Object connection, Runnable pop) {
        Attempt old = attempts.get(id);
        boolean uncertain = old != null && old.connection == connection && (old.awaiting || old.isolated);
        attempts.put(id, new Attempt(connection, null, "", uncertain));
        pop.run();
    }

    public Attempt receive(UUID id, Object connection, PackTarget publication, PackStatus status) {
        Attempt attempt = attempts.get(id);
        if (attempt == null || attempt.connection != connection || !attempt.awaiting || attempt.isolated) return null;
        // 丢弃通知也可能来自上一个已经加载的包，不能用它结束新轮次。
        if (attempt.publication != publication || status == null) return null;
        if (status != PackStatus.PENDING) attempt.awaiting = false;
        return attempt;
    }

    /** 延迟断开必须仍对应同一次推送，包括同摘要手动重推。 */
    public boolean current(UUID id, Object connection, PackTarget publication, Attempt attempt) {
        return attempt != null && attempts.get(id) == attempt && attempt.connection == connection
                && attempt.publication == publication && !attempt.isolated;
    }

    public boolean sent(UUID id, Object connection, PackTarget publication) {
        Attempt attempt = attempts.get(id);
        return attempt != null && attempt.connection == connection && attempt.publication == publication;
    }

    public void quit(UUID id) {
        attempts.remove(id);
    }
}
