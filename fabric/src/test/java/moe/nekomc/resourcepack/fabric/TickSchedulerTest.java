package moe.nekomc.resourcepack.fabric;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TickSchedulerTest {
    private final TickScheduler scheduler = new TickScheduler(Logger.getAnonymousLogger());

    @AfterEach
    void stop() {
        scheduler.shutdown();
    }

    @Test
    void cancelledAsyncTasksStayCancelledWhenTimersAreDispatched() throws Exception {
        var latch = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        scheduler.runAsyncTimer(0, 1, calls::incrementAndGet).cancel();
        scheduler.runAsyncNow(latch::countDown);
        scheduler.tick();
        assertTrue(latch.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, calls.get());
    }

    @Test
    void runsOnceOnTheServerThreadAfterExactly240Ticks() {
        var calls = new ArrayList<Thread>();
        scheduler.tick();
        scheduler.runOnServerLater(() -> calls.add(Thread.currentThread()), 240);
        for (int i = 0; i < 239; i++) scheduler.tick();
        assertTrue(calls.isEmpty());
        scheduler.tick();
        assertEquals(List.of(Thread.currentThread()), calls);
        scheduler.tick();
        assertEquals(1, calls.size());
    }

    @Test
    void sameTickTasksRetainOrderAndNestedTasksWaitForNextTick() {
        var calls = new ArrayList<String>();
        scheduler.runOnServerLater(() -> {
            calls.add("first");
            scheduler.runOnServerLater(() -> calls.add("nested"), 0);
        }, 1);
        scheduler.runOnServerLater(() -> calls.add("second"), 1);
        scheduler.tick();
        assertEquals(List.of("first", "second"), calls);
        scheduler.tick();
        assertEquals(List.of("first", "second", "nested"), calls);
        scheduler.runOnServerLater(() -> calls.add("cancelled"), 1);
        scheduler.shutdown();
        scheduler.tick();
        assertEquals(3, calls.size());
    }
}
