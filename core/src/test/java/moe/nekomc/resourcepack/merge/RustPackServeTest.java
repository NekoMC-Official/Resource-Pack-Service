package moe.nekomc.resourcepack.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.google.gson.JsonObject;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RustPackServeTest {
    private static final String OK = "{\"ok\":true}";
    private final RustPackServe.Slot slot = new RustPackServe.Slot();
    private final JsonObject frame = new JsonObject();

    @AfterEach
    void close() {
        slot.close();
    }

    @Test
    void replacesExitedProcessBeforeReuse() throws IOException {
        var old = new Worker(OK);
        assertTrue(call(old).get("ok").getAsBoolean());
        old.exit();
        assertTrue(call(new Worker(OK, OK)).get("ok").getAsBoolean());
        assertTrue(reuse().get("ok").getAsBoolean());
        assertEquals(1, old.requests);
    }

    @Test
    void reconnectsOnceOnEofDuringReuse() throws IOException {
        var old = new Worker(OK);
        assertTrue(call(old).get("ok").getAsBoolean());
        assertTrue(call(new Worker(OK, OK)).get("ok").getAsBoolean());
        assertEquals(2, old.requests);
        assertTrue(reuse().get("ok").getAsBoolean());
    }

    @Test
    void eofOnReplacementFallsBackAndCoolsDown() throws IOException {
        assertTrue(call(new Worker(OK)).get("ok").getAsBoolean());
        var replacement = new Worker();
        assertNull(call(replacement));
        assertEquals(1, replacement.requests);
        assertNull(slot.getSession());
        assertNull(reuse());
    }

    @Test
    void startupFailureFallsBackAndCoolsDown() {
        assertNull(slot.call(frame, 5000, () -> { throw new IllegalStateException("start failed"); }));
        assertNull(reuse());
    }

    @Test
    void businessErrorIsReturnedWithoutRetryOrCooldown() throws IOException {
        var worker = new Worker(OK, "{\"ok\":false,\"error\":\"conflict\"}", OK);
        assertTrue(call(worker).get("ok").getAsBoolean());
        assertEquals("conflict", reuse().get("error").getAsString());
        assertTrue(reuse().get("ok").getAsBoolean());
        assertEquals(3, worker.requests);
    }

    private JsonObject call(Worker worker) {
        return slot.call(frame, 5000, () -> {
            assertEquals(0, worker.requests, "新会话只能启动一次");
            return RustPackServeSession.start(worker);
        });
    }

    private JsonObject reuse() {
        return slot.call(frame, 5000, () -> fail("不应启动新会话"));
    }

    /** 每次写入请求才发送下一帧，响应耗尽时关闭 stdout，稳定复现检查存活后的 EOF。 */
    private static final class Worker extends Process {
        private final PipedInputStream stdout = new PipedInputStream();
        private final DataOutputStream replies = new DataOutputStream(new PipedOutputStream(stdout));
        private final ArrayDeque<String> frames;
        private boolean alive = true;
        private int requests;

        Worker(String... frames) throws IOException {
            this.frames = new ArrayDeque<>(List.of(frames));
        }

        void exit() throws IOException {
            alive = false;
            replies.close();
        }

        @Override public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override public void write(int b) { fail(); }
                @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                    assertTrue(alive);
                    requests++;
                    if (frames.isEmpty()) {
                        replies.close();
                        return;
                    }
                    byte[] payload = frames.remove().getBytes(StandardCharsets.UTF_8);
                    replies.writeInt(Integer.reverseBytes(payload.length));
                    replies.write(payload);
                    replies.flush();
                }
                @Override public void close() throws IOException { exit(); }
            };
        }

        @Override public InputStream getInputStream() { return stdout; }
        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
        @Override public boolean isAlive() { return alive; }
        @Override public int waitFor() { return exitValue(); }
        @Override public int exitValue() { assertFalse(alive); return 0; }
        @Override public void destroy() { fail(); }
    }
}
