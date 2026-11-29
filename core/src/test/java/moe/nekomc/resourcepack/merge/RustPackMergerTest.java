package moe.nekomc.resourcepack.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.pack.EntryManifest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** rps-pack 的行为契约：层序、JSON 合并、去重、确定性、缺二进制时的报错。 */
class RustPackMergerTest {

    private static Path binary() {
        String override = System.getenv("RPS_PACK_BIN");
        if (override != null && !override.isBlank()) {
            return Path.of(override);
        }
        Path windows = Path.of("build", "dist", "bin", "rps-pack.exe");
        Path unix = Path.of("build", "dist", "bin", "rps-pack");
        return Files.isRegularFile(windows) ? windows : unix;
    }

    private static RustPackMerger merger() {
        Path binary = binary();
        Assumptions.assumeTrue(Files.isRegularFile(binary), "缺少 rps-pack 可执行文件，跳过");
        return new RustPackMerger(binary, Path.of(".").toAbsolutePath(), 60_000, "override", true, "off", "");
    }

    @Test
    void layersMergeWithHighPriorityWinningAndLangDeepMerged(@TempDir Path dir) throws IOException {
        RustPackMerger merger = merger();
        Path low = zip(dir.resolve("low.zip"), Map.of(
                "pack.mcmeta", "{\"pack\":{\"pack_format\":46,\"description\":\"low\"}}",
                "assets/minecraft/lang/zh_cn.json", "{\"a\":\"1\",\"b\":\"low\"}",
                "assets/low/only.txt", "low"));
        Path high = zip(dir.resolve("high.zip"), Map.of(
                "pack.mcmeta", "{\"pack\":{\"pack_format\":46,\"description\":\"high\"}}",
                "assets/minecraft/lang/zh_cn.json", "{\"a\":\"1\",\"c\":\"high\"}",
                "assets/high/only.txt", "high"));
        List<ZipSource> sources = List.of(
                new ZipSource("low", true, low, "", 0, List.of()),
                new ZipSource("high", true, high, "", 10, List.of()));

        Path out = dir.resolve("merged.zip");
        MergeResult result = merger.merge(sources, 46, "test pack", out);

        Map<String, String> entries = EntryManifest.scan(out);
        assertTrue(entries.containsKey("assets/low/only.txt"), "低层独有条目应保留");
        assertTrue(entries.containsKey("assets/high/only.txt"), "高层独有条目应保留");
        var lang = JsonParser.parseString(readEntry(out, "assets/minecraft/lang/zh_cn.json")).getAsJsonObject();
        assertEquals("low", lang.get("b").getAsString(), "低层独有键应保留");
        assertEquals("high", lang.get("c").getAsString(), "高层独有键应保留");
        var meta = JsonParser.parseString(readEntry(out, "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        assertEquals(46, meta.get("pack_format").getAsInt());
        assertEquals("test pack", meta.get("description").getAsString());
        assertEquals(46, result.formatMin());
        assertEquals(46, result.formatMax());
    }

    @Test
    void conflictsCarryAssetKindAndPriorities(@TempDir Path dir) throws IOException {
        RustPackMerger merger = merger();
        Path low = zip(dir.resolve("low.zip"), Map.of(
                "assets/minecraft/textures/block/stone.png", "low"));
        Path high = zip(dir.resolve("high.zip"), Map.of(
                "assets/minecraft/textures/block/stone.png", "high"));
        List<ZipSource> sources = List.of(
                new ZipSource("low", true, low, "", 0, List.of()),
                new ZipSource("high", true, high, "", 10, List.of()));

        MergeResult result = merger.merge(sources, 46, "test pack", dir.resolve("merged.zip"));

        assertEquals(1, result.conflicts().size());
        MergeResult.Conflict conflict = result.conflicts().get(0);
        assertEquals("assets/minecraft/textures/block/stone.png", conflict.path());
        assertEquals("texture", conflict.kind());
        assertEquals("high", conflict.severity());
        assertEquals("replace", conflict.mode());
        assertEquals(10, conflict.winnerPriority());
        assertEquals(List.of(0), conflict.loserPriorities());
        assertEquals(40, conflict.winnerSha1().length());
        assertEquals(1, conflict.loserSha1s().size());
        assertFalse(conflict.samePriority());
        assertEquals(1, result.conflictSummary().high());
    }

    @Test
    void sameInputProducesSameSha1(@TempDir Path dir) throws IOException {
        RustPackMerger merger = merger();
        List<ZipSource> sources = List.of(
                new ZipSource("a", true, zip(dir.resolve("a.zip"), Map.of("assets/x.txt", "x")), "", 0, List.of()),
                new ZipSource("b", true, zip(dir.resolve("b.zip"), Map.of("assets/y.txt", "y")), "", 1, List.of()));
        Path one = dir.resolve("one.zip");
        Path two = dir.resolve("two.zip");
        String first = merger.merge(sources, 46, "d", one).sha1();
        String second = merger.merge(sources, 46, "d", two).sha1();
        assertEquals(first, second, "同输入两次合并必须同 sha1");
        assertEquals(Hashing.sha1Hex(one), first, "报告的 sha1 必须与磁盘产物一致");
        assertEquals(Hashing.sha1Hex(two), second, "报告的 sha1 必须与磁盘产物一致");
    }

    @Test
    void serveSessionIsReusedAcrossMerges(@TempDir Path dir) throws IOException {
        RustPackMerger merger = merger();
        List<ZipSource> sources = List.of(new ZipSource(
                "a", true, zip(dir.resolve("a.zip"), Map.of("assets/x.txt", "x")), "", 0, List.of()));
        merger.merge(sources, 46, "d", dir.resolve("one.zip"));
        int afterFirst = RustPackServe.activeSessions();
        merger.merge(sources, 46, "d", dir.resolve("two.zip"));
        assertEquals(afterFirst, RustPackServe.activeSessions(), "两次合并应复用同一个常驻会话");
        assertTrue(afterFirst >= 1, "常驻会话应已启动（旧二进制会回退一次性进程）");
    }

    @Test
    void missingBinaryIsReportedClearly(@TempDir Path dir) {
        RustPackMerger merger = new RustPackMerger(
                dir.resolve("nope/rps-pack.exe"), dir, 5_000, "override", true, "off", "");
        MergeUnavailableException error = assertThrows(MergeUnavailableException.class, () -> merger.merge(
                List.of(new ZipSource("a", true, zip(dir.resolve("a.zip"), Map.of("assets/x.txt", "x")), "", 0, List.of())),
                46, "d", dir.resolve("out.zip")));
        assertTrue(error.getMessage().contains("rps-pack"), error.getMessage());
    }

    private static String readEntry(Path zip, String name) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.getName().equals(name)) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new IllegalStateException("缺少条目 " + name);
    }

    private static Path zip(Path file, Map<String, String> entries) throws IOException {
        try (OutputStream raw = Files.newOutputStream(file); ZipOutputStream out = new ZipOutputStream(raw, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return file;
    }

    @Test
    void protectedOutputStaysReadableAndHidesLocalNames(@TempDir Path dir) throws IOException {
        Path binary = binary();
        Assumptions.assumeTrue(Files.isRegularFile(binary), "缺少 rps-pack 可执行文件，跳过");
        RustPackMerger merger = new RustPackMerger(
                binary, Path.of(".").toAbsolutePath(), 60_000, "override", true, "light", "test-salt");
        Path source = zip(dir.resolve("source.zip"), Map.of(
                "pack.mcmeta", "{\"pack\":{\"pack_format\":46,\"description\":\"plain\"}}",
                "assets/demo/only.txt", "payload"));
        List<ZipSource> sources = List.of(new ZipSource("demo", true, source, "", 0, List.of()));

        Path out = dir.resolve("protected.zip");
        merger.merge(sources, 46, "protected", out);

        byte[] bytes = Files.readAllBytes(out);
        assertEquals("PK\u0005\u0006", new String(bytes, 0, 4, StandardCharsets.ISO_8859_1));
        assertEquals(0xFF, bytes[4] & 0xFF);
        assertEquals(0xFF, bytes[5] & 0xFF);
        try (ZipFile zip = new ZipFile(out.toFile())) {
            assertEquals("payload", new String(
                    zip.getInputStream(zip.getEntry("assets/demo/only.txt")).readAllBytes(),
                    StandardCharsets.UTF_8));
        }

        int firstLocal = -1;
        for (int i = 4; i + 30 < bytes.length; i++) {
            if (bytes[i] == 0x50 && bytes[i + 1] == 0x4B && bytes[i + 2] == 0x03 && bytes[i + 3] == 0x04) {
                firstLocal = i;
                break;
            }
        }
        assertNotEquals(-1, firstLocal, "应能找到第一个本地文件头");
        int localNameLength = (bytes[firstLocal + 26] & 0xFF) | ((bytes[firstLocal + 27] & 0xFF) << 8);
        String localName = new String(bytes, firstLocal + 30, localNameLength, StandardCharsets.ISO_8859_1);
        int central = -1;
        for (int i = 30; i + 46 < bytes.length; i++) {
            if (bytes[i] == 0x50 && bytes[i + 1] == 0x4B && bytes[i + 2] == 0x01 && bytes[i + 3] == 0x02) {
                central = i;
                break;
            }
        }
        assertNotEquals(-1, central, "应能找到中央目录");
        int centralNameLength = (bytes[central + 28] & 0xFF) | ((bytes[central + 29] & 0xFF) << 8);
        String centralName = new String(bytes, central + 46, centralNameLength, StandardCharsets.ISO_8859_1);
        assertNotEquals(centralName, localName, "本地头文件名应被替换");
        assertEquals(centralName.length(), localName.length(), "替换后的文件名应与原名等长");
    }


    @Test
    void plainOutputKeepsTheOrdinaryZipPrefix(@TempDir Path dir) throws IOException {
        RustPackMerger merger = merger();
        Path source = zip(dir.resolve("plain-source.zip"), Map.of(
                "pack.mcmeta", "{\"pack\":{\"pack_format\":46,\"description\":\"plain\"}}",
                "assets/demo/plain.txt", "plain"));
        List<ZipSource> sources = List.of(new ZipSource("demo", true, source, "", 0, List.of()));

        Path out = dir.resolve("plain.zip");
        merger.merge(sources, 46, "plain", out);

        byte[] bytes = Files.readAllBytes(out);
        assertEquals("PK\u0003\u0004", new String(bytes, 0, 4, StandardCharsets.ISO_8859_1));
    }

}
