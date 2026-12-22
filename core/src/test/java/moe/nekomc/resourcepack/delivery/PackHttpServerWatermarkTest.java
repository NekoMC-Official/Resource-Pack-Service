package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackHttpServerWatermarkTest {

    private static final Logger LOGGER = Logger.getLogger("watermark-http-test");
    private static final UUID PLAYER = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

    @TempDir
    Path tempDir;

    private PackHttpServer server;
    private WatermarkService watermark;
    private HttpClient client;
    private String baseUrl;
    private byte[] base;
    private String baseSha1;

    private static byte[] zip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("pack.mcmeta"));
            zip.write("{\"pack\":{\"pack_format\":75}}".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("assets/demo/textures/block/a.png"));
            zip.write(new byte[1024]);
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

    @BeforeEach
    void startServer() throws Exception {
        base = zip();
        baseSha1 = sha1(base);
        Path file = tempDir.resolve("merged.zip");
        Files.write(file, base);
        watermark = new WatermarkService(tempDir, "comment", "secret", 1 << 20, LOGGER);
        server = new PackHttpServer(file, "127.0.0.1", 0, "/pack/merged.zip");
        server.setWatermark(watermark, "/pack/v/");
        server.start();
        baseUrl = "http://127.0.0.1:" + server.port() + "/pack/merged.zip";
        server.publish(baseUrl, baseSha1);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void servesTheVariantWithItsOwnEtagAndHidesTheBase() throws Exception {
        WatermarkService.Variant variant = watermark.variantFor(PLAYER, "Alex");
        assertNotNull(variant);
        String variantUrl = server.variantUrl(variant.sha1());

        HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(variantUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertEquals(base.length + variant.comment().length, response.body().length);
        assertEquals("\"" + variant.sha1() + "\"", response.headers().firstValue("ETag").orElse(""));
        assertArrayEquals(java.util.Arrays.copyOf(base, base.length - 2),
                java.util.Arrays.copyOf(response.body(), base.length - 2));

        Path served = tempDir.resolve("served.zip");
        Files.write(served, response.body());
        try (ZipFile zip = new ZipFile(served.toFile())) {
            assertNotNull(zip.getEntry("pack.mcmeta"));
            assertNotNull(zip.getEntry("assets/demo/textures/block/a.png"));
        }

        HttpResponse<byte[]> baseResponse = client.send(HttpRequest.newBuilder(URI.create(baseUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, baseResponse.statusCode());
    }

    @Test
    void headAndConditionalRequestsMatchTheVariant() throws Exception {
        WatermarkService.Variant variant = watermark.variantFor(PLAYER, "Alex");
        String variantUrl = server.variantUrl(variant.sha1());
        int length = base.length + variant.comment().length;

        HttpResponse<Void> head = client.send(HttpRequest.newBuilder(URI.create(variantUrl))
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(200, head.statusCode());
        assertEquals(String.valueOf(length), head.headers().firstValue("Content-Length").orElse(""));

        HttpResponse<byte[]> notModified = client.send(HttpRequest.newBuilder(URI.create(variantUrl))
                .header("If-None-Match", "\"" + variant.sha1() + "\"").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(304, notModified.statusCode());
        assertEquals(0, notModified.body().length);
    }

    @Test
    void unknownVariantAndPlainPathAreNotServed() throws Exception {
        String unknown = server.variantUrl("0000000000000000000000000000000000000000");
        HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(unknown)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, response.statusCode());

        String plain = server.variantUrl("");
        HttpResponse<byte[]> plainResponse = client.send(HttpRequest.newBuilder(URI.create(plain)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(404, plainResponse.statusCode());
    }

    @Test
    void variantUrlKeepsThePublicPathPrefix() throws Exception {
        String prefixed = "http://127.0.0.1:" + server.port() + "/rps/pack/merged.zip";
        server.publish(prefixed, baseSha1);
        WatermarkService.Variant variant = watermark.variantFor(PLAYER, "Alex");
        String variantUrl = server.variantUrl(variant.sha1());
        assertTrue(variantUrl.endsWith("/rps/pack/v/" + variant.sha1()), variantUrl);
        assertTrue(variantUrl.startsWith("http://127.0.0.1:" + server.port() + "/rps/"), variantUrl);
    }

    @Test
    void digestRoutePreservesProxyPrefixAndRevocationAlsoRetiresVariants() throws Exception {
        String origin = "http://localhost:" + server.port();
        server.publish(origin + "/proxy/packs/default/" + baseSha1 + ".zip?q=one", baseSha1);
        var variant = watermark.variantFor(PLAYER, "Alex");
        assertEquals(origin + "/proxy/pack/v/" + variant.sha1() + "?q=one", server.variantUrl(variant.sha1()));
        server.publish("", "");
        var response = client.send(HttpRequest.newBuilder(URI.create(baseUrl).resolve("/pack/v/" + variant.sha1()))
                .build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(404, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    }
}
