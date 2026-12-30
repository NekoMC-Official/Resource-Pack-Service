package moe.nekomc.resourcepack.merge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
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
import javax.imageio.ImageIO;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.core.PublicationStaging;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.pack.EntryManifest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.io.TempDirFactory;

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

    private static Path requireBinary() {
        Path binary = binary();
        Assumptions.assumeTrue(Files.isRegularFile(binary), "缺少 rps-pack 可执行文件，跳过");
        return binary;
    }

    private static RustPackMerger merger() {
        return new RustPackMerger(requireBinary(), Path.of(".").toAbsolutePath(), 60_000, "override", true, "off", "");
    }

    @Test
    void legacyMergerAndReportsOnlyAcceptRequestsWithoutIcons(@TempDir Path dir) throws IOException {
        var merger = new RustPackMerger(dir, dir, 5000, "override", true, "off", "");
        String report = "{\"ok\":true,\"bytes\":1,\"entries\":1,\"sha1\":\"" + "0".repeat(40) + "\"}";
        Merger legacy = (sources, format, description, out) -> merger.result(report, 0, out, false);
        assertEquals(MergeResult.IconStatus.NONE, legacy.merge(List.of(), 0, "", dir, null).iconStatus());
        assertThrows(MergeUnavailableException.class, () -> legacy.merge(List.of(), 0, "", dir, dir));
        var failure = assertThrows(MergeUnavailableException.class, () -> merger.result(report, 0, dir, true));
        assertTrue(failure.getMessage().contains("pack-icon"));
        String noStatus = report.replace("{", "{\"pack_icon_checked\":true,");
        assertEquals(MergeResult.IconStatus.IO_ERROR, merger.result(noStatus, 0, dir, true).iconStatus());
    }

    @Test
    void oneShotUsesAbsoluteCommandAndDirectory() {
        Path work = Path.of("sub", ".", "data");
        Path binary = work.resolve("bin/../bin/rps-pack");
        var merger = new RustPackMerger(binary, work, 5_000, "override", true, "off", "");
        var builder = merger.oneShot(work.resolve("out.zip").toAbsolutePath());
        assertEquals(binary.toAbsolutePath().normalize().toString(), builder.command().getFirst());
        assertEquals(work.toAbsolutePath().normalize(), builder.directory().toPath());
    }

    // Windows 的默认临时目录可能与工作目录不在同一盘，无法构造相对路径。
    static class LocalTemp implements TempDirFactory {
        @Override
        public Path createTempDirectory(AnnotatedElementContext element, ExtensionContext context) throws IOException {
            return Files.createTempDirectory(Path.of("build").toAbsolutePath(), "one-shot-");
        }
    }

    @Test
    void relativeBinaryRunsOneShotAfterServeStartupFailure(@TempDir(factory = LocalTemp.class) Path dir)
            throws IOException {
        Path source = requireBinary();
        Path work = Path.of("").toAbsolutePath().relativize(dir).resolve("sub/data");
        Path binary = Files.copy(source, Files.createDirectories(work.resolve("bin")).resolve(source.getFileName()));
        assertTrue(binary.toFile().setExecutable(true) || Files.isExecutable(binary));
        // 用目录阻止常驻进程打开日志，确保合并只能走一次性进程。
        Files.createDirectory(work.resolve("rps-pack-serve.log"));
        var merger = new RustPackMerger(binary, work, 10_000, "override", true, "off", "");
        var input = zip(dir.resolve("source.zip"), Map.of("assets/x.txt", "x"));
        var sources = List.of(new ZipSource("a", true, input, "", 0, List.of()));
        try {
            Path out = dir.resolve("out.zip");
            var result = mergeWithIcon(merger, sources, work, out);
            assertEquals("x", readEntry(out, "assets/x.txt"));
            assertEquals(Hashing.sha1Hex(out), result.sha1());
        } finally {
            RustPackServe.close(binary);
        }
    }

    @Test
    void rootAliasAcceptsRealStagingPathAndRejectsChildLinks(@TempDir Path dir) throws Exception {
        var binary = requireBinary();
        Path real = Files.createDirectory(dir.resolve("real"));
        Path link = dir.resolve("link");
        Path outside = Files.createDirectory(dir.resolve("outside"));
        if (System.getProperty("os.name").startsWith("Windows")) {
            var junctions = new ProcessBuilder("pwsh", "-NoProfile", "-Command",
                    "New-Item -ItemType Junction -Path link -Target (Resolve-Path real).Path -ErrorAction Stop; "
                    + "New-Item -ItemType Junction -Path real/escape -Target (Resolve-Path outside).Path -ErrorAction Stop")
                    .directory(dir.toFile()).redirectErrorStream(true).start();
            String output = new String(junctions.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, junctions.waitFor(), output);
        } else {
            Files.createSymbolicLink(link, real);
            Files.createSymbolicLink(real.resolve("escape"), outside);
        }
        assertTrue(Files.isSameFile(link.resolve("escape"), outside));
        var merger = new RustPackMerger(binary, link, 10_000, "strict", true, "off", "");
        var out = dir.resolve("out.zip");
        assertEquals(real.toRealPath(), merger.oneShot(out).directory().toPath());
        var icon = real.resolve("icon.png");
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", icon.toFile());
        Files.copy(icon, outside.resolve("icon.png"));
        byte[] bytes = merger.readIcon(link, Path.of("icon.png"));
        assertArrayEquals(Files.readAllBytes(icon), bytes);
        assertThrows(IOException.class, () -> merger.readIcon(link, Path.of("escape/icon.png")));
        var staged = PublicationStaging.INSTANCE.writeIcon(link, bytes, new java.util.ArrayList<>());
        assertEquals(real.toRealPath(), staged.getParent());
        var input = zip(dir.resolve("source.zip"), Map.of("pack.png", "old"));
        try {
            var result = merger.merge(List.of(ZipSource.of("base", input, 0)), 46, "", out, staged, Hashing.sha1Hex(bytes));
            assertEquals(MergeResult.IconStatus.APPLIED, result.iconStatus(), result.warnings().toString());
            try (var archive = new ZipFile(out.toFile())) {
                assertArrayEquals(bytes, archive.getInputStream(archive.getEntry("pack.png")).readAllBytes());
            }
            PublicationStaging.INSTANCE.cleanIconSnapshots(link);
            assertFalse(Files.exists(staged));
        } finally {
            RustPackServe.close(binary);
        }
    }

    @Test
    void serveRespectsEachWorkingDirectoryForTheSameBinary(@TempDir Path dir) throws IOException {
        Path binary = requireBinary();
        var input = zip(dir.resolve("source.zip"), Map.of("pack.png", "old"));
        try {
            for (String name : List.of("a", "b")) {
                Path work = Files.createDirectory(dir.resolve(name));
                var merger = new RustPackMerger(binary, work, 10_000, "strict", true, "off", "");
                mergeWithIcon(merger, List.of(ZipSource.of("a", input, 0)), work, work.resolve("out.zip"));
            }
        } finally {
            RustPackServe.close(binary);
        }
    }

    private static MergeResult mergeWithIcon(RustPackMerger merger, List<ZipSource> sources, Path work, Path out)
            throws IOException {
        Path icon = work.resolve("icon.png");
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", icon.toFile());
        var result = merger.merge(sources, 46, "test", out, icon);
        try (var zip = new ZipFile(out.toFile())) {
            assertArrayEquals(Files.readAllBytes(icon), zip.getInputStream(zip.getEntry("pack.png")).readAllBytes());
        }
        return result;
    }

    @Test
    void rejectsNonCanonicalGuardPaths() {
        assertThrows(IllegalArgumentException.class,
                () -> new MergeGuards(List.of("assets\\*/items/*.json"), "error", 97));
    }

    @Test
    void sharedMultilayerFixtures(@TempDir Path dir) throws IOException {
        Path binary = requireBinary();
        Path root = Path.of("../rust/rps-pack/tests/fixtures/multilayer");
        var manifest = JsonParser.parseString(Files.readString(root.resolve("MANIFEST.json"))).getAsJsonObject();
        var expected = manifest.getAsJsonObject("expected_merge");
        var sources = new java.util.ArrayList<ZipSource>();
        for (var file : manifest.getAsJsonArray("files")) {
            var layer = file.getAsJsonObject();
            String id = layer.get("filename").getAsString();
            Path path = root.resolve(id);
            assertEquals(layer.get("bytes").getAsLong(), Files.size(path));
            assertEquals(layer.get("sha1").getAsString(), Hashing.sha1Hex(path));
            sources.add(new ZipSource(id, true, path, "", layer.get("priority").getAsInt(), List.of()));
        }
        var guards = new MergeGuards(List.of("assets/*/items/*.json"), "error", 97);
        var merger = new RustPackMerger(binary, Path.of(".").toAbsolutePath(), 60_000, "override", true, "off", "", guards);
        Path out = dir.resolve("layers.zip");
        var result = merger.merge(sources.subList(0, 3), 0, "layers", out);
        assertEquals(0, result.conflictSummary().total());
        var entries = EntryManifest.scan(out);
        assertTrue(entries.containsKey(expected.get("marker").getAsString()));
        var pack = JsonParser.parseString(readEntry(out, "pack.mcmeta")).getAsJsonObject().getAsJsonObject("pack");
        for (String key : List.of("min_format", "max_format", "pack_format")) {
            assertEquals(manifest.getAsJsonObject("pack").get(key), pack.get(key));
        }
        var atlas = expected.getAsJsonObject("atlas");
        var merged = JsonParser.parseString(readEntry(out, atlas.get("path").getAsString())).getAsJsonObject();
        var resources = new com.google.gson.JsonArray();
        merged.getAsJsonArray("sources").forEach(s -> resources.add(s.getAsJsonObject().get("resource")));
        assertEquals(atlas.getAsJsonArray("resources").size(), resources.size());
        atlas.getAsJsonArray("resources").forEach(id -> assertTrue(resources.contains(id)));
        for (var id : expected.getAsJsonArray("items")) {
            String item = readEntry(out, "assets/" + id.getAsString().replace(":", "/items/") + ".json");
            String model = JsonParser.parseString(item).getAsJsonObject().getAsJsonObject("model").get("model").getAsString();
            String body = readEntry(out, "assets/" + model.replace(":", "/models/") + ".json");
            String texture = JsonParser.parseString(body).getAsJsonObject().getAsJsonObject("textures").get("0").getAsString();
            assertTrue(entries.containsKey("assets/" + texture.replace(":", "/textures/") + ".png"));
        }
        for (int i = 0; i < 2; i++) {
            var inputs = new java.util.ArrayList<>(sources.subList(0, 3));
            inputs.add(sources.get(3 + i));
            var failure = assertThrows(MergeUnavailableException.class, () -> merger.merge(inputs, 0, "layers", out));
            String message = failure.getMessage();
            assertTrue(message.contains(manifest.getAsJsonArray("negative_cases").get(i).getAsJsonObject().get("path").getAsString()));
            assertTrue(message.contains(inputs.getLast().id()));
            assertTrue(message.contains(i == 0 ? sources.get(1).id() : "15..15"));
            assertEquals(result.sha1(), Hashing.sha1Hex(out));
        }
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
        RustPackMerger merger = new RustPackMerger(
                requireBinary(), Path.of(".").toAbsolutePath(), 60_000, "override", true, "light", "test-salt");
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
