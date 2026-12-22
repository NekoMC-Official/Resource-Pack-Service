package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;
import org.junit.jupiter.api.Test;

class PackReceiptsTest {
    private final UUID player = UUID.randomUUID();
    private final Object connection = new Object();
    private final PackTarget a = new PackTarget("a", "A");
    private final PackTarget b = new PackTarget("b", "B");
    private final List<String> packets = new ArrayList<>();
    private final List<Runnable> timers = new ArrayList<>();
    private final PackReceipts receipts = new PackReceipts();

    private PackReceipts.Route route(boolean required) {
        return new PackReceipts.Route(() -> true, () -> packets.add("pop"), timers::add,
                required ? () -> packets.add("disconnect") : null);
    }

    private void send(PackTarget target, boolean required) {
        receipts.send(player, connection, target, target.sha1(), route(required), () -> packets.add(target.sha1()));
    }

    @Test
    void supersededTerminalOnlyReleasesLatestPushAndRequiredStillApplies() {
        for (var late : new PackStatus[]{PackStatus.LOADED, PackStatus.DECLINED, PackStatus.FAILED,
                PackStatus.INVALID_URL, null}) {
            for (boolean withdraw : List.of(false, true)) {
                receipts.quit(player);
                packets.clear();
                timers.clear();
                send(a, true);
                if (withdraw) receipts.withdraw(player, connection, route(true));
                send(b, true);
                assertEquals(List.of("A"), packets);
                assertTrue(receipts.sent(player, connection, b));
                assertNull(receipts.receive(player, connection, b, PackStatus.PENDING));
                assertNull(receipts.receive(player, connection, b, late));
                assertEquals(List.of("A", "pop", "B"), packets);
                assertEquals(1, timers.size());
                timers.getFirst().run();
                assertEquals(List.of("A", "pop", "B"), packets);

                for (PackStatus refusal : List.of(PackStatus.DECLINED, PackStatus.FAILED, PackStatus.INVALID_URL)) {
                    var actual = receipts.receive(player, connection, b, refusal);
                    assertEquals("B", actual.sha1());
                    assertTrue(receipts.current(player, connection, b, actual));
                    assertTrue(PackReceipts.mustDisconnect(true, refusal));
                    assertFalse(PackReceipts.mustDisconnect(false, refusal));
                    send(b, true);
                    assertFalse(receipts.current(player, connection, b, actual));
                }
                assertEquals("B", receipts.receive(player, connection, b, PackStatus.LOADED).sha1());
                assertFalse(PackReceipts.mustDisconnect(true, PackStatus.LOADED));
            }
        }
    }

    @Test
    void timeoutUsesLatestPolicyAndOriginalDeadline() {
        send(a, true);
        receipts.withdraw(player, connection, route(false));
        send(b, true);
        assertEquals(240, PackReceipts.TIMEOUT_TICKS);
        assertEquals(1, timers.size());
        timers.getFirst().run();
        assertEquals(List.of("A", "disconnect"), packets);
        assertNull(receipts.receive(player, connection, b, PackStatus.DECLINED));
    }

    @Test
    void optionalTimeoutAdvancesAndOldTimerCannotDisruptAnotherAttempt() {
        send(a, false);
        send(b, false);
        timers.getFirst().run();
        send(a, true);
        timers.getFirst().run();
        assertEquals(List.of("A", "pop", "B"), packets);
        assertNull(receipts.receive(player, connection, a, PackStatus.FAILED));
        assertEquals(List.of("A", "pop", "B", "pop", "A"), packets);
        assertEquals("A", receipts.receive(player, connection, a, PackStatus.LOADED).sha1());
    }

    @Test
    void withdrawalSupersedesQueuedPushThenLeavesConnectionIdle() {
        receipts.withdraw(player, connection, route(true));
        send(a, true);
        send(b, true);
        receipts.withdraw(player, connection, route(true));
        assertEquals(List.of("pop", "A"), packets);
        assertNull(receipts.receive(player, connection, b, PackStatus.DECLINED));
        assertFalse(receipts.sent(player, connection, b));
        send(b, true);
        assertNotNull(receipts.receive(player, connection, b, PackStatus.LOADED));
        send(a, true);
        assertNotNull(receipts.receive(player, connection, a, PackStatus.LOADED));
        receipts.withdraw(player, connection, route(true));
        assertEquals(List.of("pop", "A", "pop", "B", "pop", "A", "pop"), packets);
    }

    @Test
    void reconnectInvalidatesTimersAndOldReceipts() {
        send(a, true);
        send(b, true);
        receipts.quit(player);
        Object next = new Object();
        receipts.send(player, next, b, "variant", route(true), () -> packets.add("variant"));
        timers.getFirst().run();
        assertNull(receipts.receive(player, connection, b, PackStatus.DECLINED));
        assertEquals("variant", receipts.receive(player, next, b, PackStatus.LOADED).sha1());
        assertEquals(List.of("A", "variant"), packets);
    }
}
