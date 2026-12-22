package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WatermarkServiceTest {

    private static final Logger LOGGER = Logger.getLogger("watermark-test");
    private static final UUID PLAYER = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @TempDir
    Path tempDir;

    private static byte[] zip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("pack.mcmeta"));
            zip.write("{\"pack\":{\"pack_format\":75}}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("assets/demo/textures/block/a.png"));
            zip.write(new byte[512]);
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static String sha1(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(data);
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(String.format(java.util.Locale.ROOT, "%02x", value));
        }
        return hex.toString();
    }

    private static byte[] patched(byte[] base, byte[] comment) {
        byte[] out = new byte[base.length - 2 + 2 + comment.length];
        System.arraycopy(base, 0, out, 0, base.length - 2);
        out[base.length - 2] = (byte) (comment.length & 0xFF);
        out[base.length - 1] = (byte) ((comment.length >>> 8) & 0xFF);
        System.arraycopy(comment, 0, out, base.length, comment.length);
        return out;
    }

    @Test
    void variantIsDeterministicAndMatchesTheWholePatchedFile() throws Exception {
        byte[] base = zip();
        Path file = tempDir.resolve("merged.zip");
        Files.write(file, base);
        WatermarkService service = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        service.reset(file, sha1(base));
        assertTrue(service.enabled());

        WatermarkService.Variant first = service.variantFor(PLAYER, "Alex");
        WatermarkService.Variant second = service.variantFor(PLAYER, "Alex");
        assertNotNull(first);
        assertEquals(32, first.comment().length);
        assertEquals(first.sha1(), second.sha1());
        assertArrayEquals(first.comment(), second.comment());
        assertEquals(first.sha1(), sha1(patched(base, first.comment())));
        assertEquals(base.length, first.baseSize());
        service.record(PLAYER, "Alex", first.sha1());
        service.record(PLAYER, "Alex", first.sha1());

        WatermarkService.Variant again = service.find(first.sha1());
        assertNotNull(again);
        assertArrayEquals(first.comment(), again.comment());
        Optional<WatermarkService.Issued> record = service.lookup(first.sha1());
        assertTrue(record.isPresent());
        assertEquals(PLAYER, record.get().player());
        assertEquals("Alex", record.get().name());
        assertEquals(sha1(base), record.get().baseSha1());
        assertEquals(1, Files.readAllLines(tempDir.resolve("watermarks.tsv")).size());
    }

    @Test
    void variantSurvivesRestartThroughTheLedger() throws Exception {
        byte[] base = zip();
        Path file = tempDir.resolve("merged.zip");
        Files.write(file, base);
        WatermarkService before = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        before.reset(file, sha1(base));
        WatermarkService.Variant variant = before.variantFor(PLAYER, "Alex");
        before.record(PLAYER, "Alex", variant.sha1());

        WatermarkService after = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        after.reset(file, sha1(base));
        WatermarkService.Variant restored = after.find(variant.sha1());
        assertNotNull(restored);
        assertArrayEquals(variant.comment(), restored.comment());
        assertEquals(PLAYER, after.lookup(variant.sha1()).orElseThrow().player());
    }

    @Test
    void resetDropsThePreviousBase() throws Exception {
        byte[] base = zip();
        Path file = tempDir.resolve("merged.zip");
        Files.write(file, base);
        WatermarkService service = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        service.reset(file, sha1(base));
        WatermarkService.Variant variant = service.variantFor(PLAYER, "Alex");

        byte[] other = zip();
        other[30] ^= 0x01;
        Path next = tempDir.resolve("next.zip");
        Files.write(next, other);
        Runnable activate = service.prepareReset(next, sha1(other));
        assertNotNull(service.find(variant.sha1()));
        activate.run();
        assertNull(service.find(variant.sha1()));
    }

    @Test
    void refusesAPackThatAlreadyCarriesAnEocdComment() throws Exception {
        byte[] base = zip();
        byte[] withComment = new byte[base.length + 2];
        System.arraycopy(base, 0, withComment, 0, base.length - 2);
        withComment[base.length - 2] = 2;
        withComment[base.length - 1] = 0;
        withComment[base.length] = 1;
        withComment[base.length + 1] = 2;
        Path file = tempDir.resolve("commented.zip");
        Files.write(file, withComment);
        WatermarkService service = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        service.reset(file, sha1(withComment));
        assertFalse(service.enabled());
        assertNull(service.variantFor(PLAYER, "Alex"));
    }

    @Test
    void offModeDoesNotTouchTheLedger() throws Exception {
        Path ledger = tempDir.resolve("watermarks.tsv");
        WatermarkService service = new WatermarkService(tempDir, "off", "", 1 << 20, LOGGER);
        assertFalse(service.enabled());
        assertEquals("off", service.mode());
        assertFalse(Files.exists(ledger));
        assertNull(service.variantFor(PLAYER, "Alex"));
    }

    @Test
    void oldVariantStopsMatchingAfterTheBaseFileChanges() throws Exception {
        byte[] base = zip();
        Path pack = tempDir.resolve("pack.zip");
        Files.write(pack, base);
        WatermarkService service = new WatermarkService(tempDir, "comment", "secret", 1024 * 1024, LOGGER);
        service.reset(pack, sha1(base));
        WatermarkService.Variant variant = service.variantFor(PLAYER, "Alex");
        assertNotNull(service.find(variant.sha1()));

        Files.write(pack, java.util.Arrays.copyOf(base, base.length + 1));

        assertNull(service.find(variant.sha1()));
    }
}
