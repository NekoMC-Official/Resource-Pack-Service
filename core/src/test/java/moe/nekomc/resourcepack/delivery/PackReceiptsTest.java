package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;
import org.junit.jupiter.api.Test;

class PackReceiptsTest {
    private final PackReceipts receipts = new PackReceipts();
    private final UUID player = UUID.randomUUID();
    private final Object connection = new Object();
    private final PackTarget a = new PackTarget("one", "a");
    private final PackTarget b = new PackTarget("two", "b");
    private final List<String> packets = new ArrayList<>();

    private PackReceipts.Attempt send(PackTarget target) {
        return receipts.send(player, connection, target, target.sha1(),
                () -> packets.add("pop"), () -> packets.add(target.sha1()));
    }

    private void assertUnattributed(PackReceipts.Attempt replacement) {
        assertTrue(replacement.isolated());
        for (PackStatus late : List.of(PackStatus.LOADED, PackStatus.DECLINED, PackStatus.FAILED,
                PackStatus.PENDING, PackStatus.INVALID_URL, PackStatus.LOADED)) {
            var receipt = receipts.receive(player, connection, b, late);
            assertNull(receipt, "过期回执必须在写入状态或触发断开之前丢弃");
            assertFalse(receipts.current(player, connection, b, replacement));
        }
    }

    @Test
    void interruptedPushPopsFirstAndNeverAttributesLateSuccessRejectionOrFailure() {
        send(a);
        assertNotNull(receipts.receive(player, connection, a, PackStatus.PENDING));
        assertUnattributed(send(b));
        assertEquals(List.of("a", "pop", "b"), packets);
    }

    @Test
    void retiredAndDiscardedReceiptsCannotEndAnotherRound() {
        send(a);
        assertNull(receipts.receive(player, connection, a, null));
        assertNull(receipts.receive(player, connection, b, PackStatus.LOADED));
        assertUnattributed(send(b));
    }

    @Test
    void withdrawalAndRepushPreserveIsolationUntilReconnect() {
        send(a);
        receipts.withdraw(player, connection, () -> packets.add("pop"));
        assertNull(receipts.receive(player, connection, a, PackStatus.DECLINED));
        assertUnattributed(send(b));
        assertEquals(List.of("a", "pop", "b"), packets);
        receipts.quit(player);
        Object next = new Object();
        var fresh = receipts.send(player, next, b, "variant", () -> fail(), () -> {});
        assertNull(receipts.receive(player, connection, b, PackStatus.DECLINED));
        assertSame(fresh, receipts.receive(player, next, b, PackStatus.LOADED));
        assertEquals("variant", fresh.sha1());
    }

    @Test
    void completedRoundsRemainTrackableAndDelayedKickRequiresExactAttempt() {
        var first = send(a);
        assertSame(first, receipts.receive(player, connection, a, PackStatus.DECLINED));
        assertTrue(receipts.current(player, connection, a, first));
        assertNull(receipts.receive(player, connection, a, PackStatus.DECLINED));
        var retry = send(a);
        assertFalse(receipts.current(player, connection, a, first));
        assertSame(retry, receipts.receive(player, connection, a, PackStatus.LOADED));
        var next = send(b);
        assertFalse(next.isolated());
        assertSame(next, receipts.receive(player, connection, b, PackStatus.LOADED));
        assertEquals(List.of("a", "a", "b"), packets);
    }
}
