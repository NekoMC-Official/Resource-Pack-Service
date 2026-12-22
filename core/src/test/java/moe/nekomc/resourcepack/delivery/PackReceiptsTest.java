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
        assertEquals(List.of("A", "pop", "B"), packets);
        assertNull(receipts.receive(player, connection, a, PackStatus.LOADED));
        assertEquals(List.of("A", "pop", "B", "pop", "A"), packets);
        assertEquals("A", receipts.receive(player, connection, a, PackStatus.LOADED).sha1());
    }

    @Test
    void optionalTimeoutCannotAttributeEitherTerminalToTheReplacement() {
        for (var late : List.of(PackStatus.LOADED, PackStatus.DECLINED, PackStatus.FAILED)) {
            for (boolean oldFirst : List.of(true, false)) {
                receipts.quit(player);
                packets.clear();
                timers.clear();
                send(a, false);
                send(b, false);
                timers.getFirst().run();
                assertEquals(List.of("A", "pop", "B"), packets);
                assertNull(receipts.receive(player, connection, b, PackStatus.PENDING));
                assertNull(receipts.receive(player, connection, b, oldFirst ? late : PackStatus.LOADED));
                assertNull(receipts.receive(player, connection, b, oldFirst ? PackStatus.LOADED : late));
                send(b, false);
                assertEquals("B", receipts.receive(player, connection, b, PackStatus.LOADED).sha1());
            }
        }
    }

    @Test
    void reconnectClearsUnresolvedOptionalTimeout() {
        send(a, false);
        send(b, false);
        timers.getFirst().run();
        assertNull(receipts.receive(player, connection, b, PackStatus.LOADED));
        receipts.quit(player);
        Object fresh = new Object();
        receipts.send(player, fresh, b, "B", route(false), () -> packets.add("B"));
        assertNull(receipts.receive(player, connection, b, PackStatus.FAILED));
        assertEquals("B", receipts.receive(player, fresh, b, PackStatus.LOADED).sha1());
    }

    @Test
    void silentPublicationInvalidatesQueuedTimeoutWithoutPopOrDisconnect() {
        for (boolean required : List.of(true, false)) {
            receipts.quit(player);
            timers.clear();
            packets.clear();
            var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
            var route = new PackReceipts.Route(valid::get, () -> packets.add("pop"), timers::add,
                    required ? () -> packets.add("disconnect") : null);
            send(a, required);
            receipts.send(player, connection, b, "B", route, () -> packets.add("B"));
            assertTrue(receipts.sent(player, connection, b));
            valid.set(false);
            timers.getFirst().run();
            assertFalse(receipts.sent(player, connection, b));
            assertEquals(List.of("A"), packets);
            var c = new PackTarget("c", "C");
            send(c, required);
            assertEquals(2, timers.size());
            assertNull(receipts.receive(player, connection, c, PackStatus.DECLINED));
            assertEquals(List.of("A", "pop", "C"), packets);
            assertEquals("C", receipts.receive(player, connection, c, PackStatus.LOADED).sha1());
        }
    }

    private void withdrawOnTimeout() {
        send(a, false);
        receipts.withdraw(player, connection, route(false));
        timers.getLast().run();
        assertEquals(List.of("A", "pop"), packets);
        assertFalse(receipts.sent(player, connection, a));
    }

    @Test
    void optionalPushAfterTimedOutWithdrawalInheritsOutstandingTerminals() {
        for (var late : List.of(PackStatus.LOADED, PackStatus.DECLINED, PackStatus.FAILED)) {
            receipts.quit(player);
            packets.clear();
            withdrawOnTimeout();
            send(b, false);
            assertEquals(List.of("A", "pop", "B"), packets);
            assertNull(receipts.receive(player, connection, b, late));
            assertNull(receipts.receive(player, connection, b, PackStatus.LOADED));
            send(a, false);
            assertEquals("A", receipts.receive(player, connection, a, PackStatus.LOADED).sha1());
        }
    }

    @Test
    void onlyValidRequiredPushAfterTimedOutWithdrawalRequestsReconnect() {
        withdrawOnTimeout();
        var stale = new PackReceipts.Route(() -> false, () -> fail(), task -> fail(), () -> fail());
        receipts.send(player, connection, b, "B", stale, () -> fail());
        assertNull(receipts.receive(player, connection, b, PackStatus.PENDING));
        assertNull(receipts.receive(player, new Object(), b, PackStatus.DECLINED));
        send(b, true);
        assertEquals(List.of("A", "pop", "disconnect"), packets);
        assertFalse(receipts.sent(player, connection, b));
        assertNull(receipts.receive(player, connection, b, PackStatus.DECLINED));
    }

    @Test
    void idleTerminalAfterTimedOutWithdrawalRestoresTracking() {
        for (boolean required : List.of(false, true)) {
            receipts.quit(player);
            packets.clear();
            withdrawOnTimeout();
            assertNull(receipts.receive(player, connection, a, PackStatus.FAILED));
            send(b, required);
            assertEquals(List.of("A", "pop", "B"), packets);
            assertEquals("B", receipts.receive(player, connection, b, PackStatus.LOADED).sha1());
        }
    }

    @Test
    void timedOutWithdrawalPreservesMultipleOutstandingTerminalsUntilQuit() {
        send(a, false);
        send(b, false);
        timers.getLast().run();
        receipts.withdraw(player, connection, route(false));
        timers.getLast().run();
        assertNull(receipts.receive(player, connection, b, PackStatus.LOADED));
        send(a, false);
        assertNull(receipts.receive(player, connection, a, PackStatus.FAILED));
        receipts.withdraw(player, connection, route(false));
        timers.getLast().run();
        receipts.quit(player);
        send(b, true);
        assertEquals("B", receipts.receive(player, connection, b, PackStatus.LOADED).sha1());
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
