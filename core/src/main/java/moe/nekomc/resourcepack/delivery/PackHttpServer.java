package moe.nekomc.resourcepack.delivery;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.pack.PackChannel;

/** 各通道共用监听端口和带宽，仅默认通道提供兼容地址。 */
public final class PackHttpServer implements AutoCloseable {

    private static final String THREAD_PREFIX = "rps-http-";
    private static final Logger LOGGER = Logger.getLogger("rps-http");
    private static final int DEFAULT_MAX_CONCURRENT = 64;
    // 每个在途下载占一个线程；上限压住配置误填，避免一次开出几千个线程。
    private static final int MAX_SLOTS = 256;
    private static final int MAX_POOL_THREADS = MAX_SLOTS + 8;
    private static final int MIN_POOL_THREADS = 8;
    private static final int TRANSFER_CHUNK = 64 * 1024;
    private static final long SLOT_WAIT_MILLIS = 100L;
    // 线程忙时最多排这么多连接；再多说明已经过载，直接拒绝，不再无限堆任务。
    private static final int QUEUE_CAPACITY = 512;

    private final Path zipFile;
    private final String bind;
    private final int configuredPort;
    private final String urlPath;
    private final int threads;
    private final Semaphore slots;
    private final TokenBucket egress;
    private final AtomicLong rejected = new AtomicLong();
    // null 表示首轮尚未就绪，file 为 null 表示已发布空态。
    private record Publication(Path file, String url, String sha1, String originalDigest) {}
    private final Map<String, Publication> publications = new HashMap<>();
    private final Map<String, WatermarkService> watermarks = new HashMap<>();
    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile int actualPort = -1;
    private volatile String variantPath = "/pack/v/";

    public PackHttpServer(Path zipFile, String bind, int port, String urlPath) {
        this(zipFile, bind, port, urlPath, DEFAULT_MAX_CONCURRENT, 0L);
    }

    /**
     * @param maxConcurrent 同时在途的下载上限，占满时新请求直接 503
     * @param egressBytesPerSecond 全局限速（字节/秒），0 表示不限
     */
    public PackHttpServer(
            Path zipFile, String bind, int port, String urlPath, int maxConcurrent, long egressBytesPerSecond) {
        this(zipFile, bind, port, urlPath, maxConcurrent, egressBytesPerSecond, false);
    }

    public PackHttpServer(Path zipFile, String bind, int port, String urlPath, int maxConcurrent,
                          long egressBytesPerSecond, boolean serveBeforeReady) {
        this.zipFile = zipFile;
        if (serveBeforeReady) publications.put("default", new Publication(zipFile, "", "", ""));
        this.bind = bind == null || bind.isBlank() ? "0.0.0.0" : bind.trim();
        // 端口合法性留到 start 里检查：那里能把失败统一转成 IOException，由调用方降级而不是让插件半死。
        this.configuredPort = port;
        String path = urlPath == null || urlPath.isBlank() ? "/pack/merged.zip" : urlPath.trim();
        this.urlPath = path.startsWith("/") ? path : "/" + path;
        int window = Math.max(1, Math.min(maxConcurrent, MAX_SLOTS));
        this.slots = new Semaphore(window, true);
        // 线程要比槽位多几条，否则槽位占满时没人能接住新连接、也就发不出 503。
        this.threads = Math.min(MAX_POOL_THREADS, Math.max(MIN_POOL_THREADS, window + MIN_POOL_THREADS));
        this.egress = new TokenBucket(egressBytesPerSecond);
    }

    /** 绑定端口并开始服务；port 传 0 时由系统分配，实际端口用 {@link #port()} 取。 */
    public synchronized void start() throws IOException {
        if (server != null) {
            return;
        }
        if (configuredPort < 0 || configuredPort > 65535) {
            throw new IOException("delivery.http.port 超出范围：" + configuredPort);
        }
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, THREAD_PREFIX + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                factory,
                (task, owner) -> {
                    rejected.incrementAndGet();
                    LOGGER.warning("HTTP 请求队列已满，拒绝新连接；累计 " + rejected.get() + " 次");
                });
        HttpServer created = null;
        try {
            created = HttpServer.create(new InetSocketAddress(bind, configuredPort), 0);
            created.setExecutor(pool);
            created.createContext("/", exchange -> {
            try {
                handle(exchange);
            } catch (IOException error) {
                LOGGER.log(java.util.logging.Level.FINE, "资源包请求提前中断", error);
                throw error;
            } catch (RuntimeException error) {
                LOGGER.log(java.util.logging.Level.SEVERE, "处理资源包请求失败", error);
                throw error;
            }
        });
            created.start();
        } catch (IOException error) {
            if (created != null) {
                created.stop(0);
            }
            pool.shutdownNow();
            throw error;
        } catch (RuntimeException error) {
            if (created != null) {
                created.stop(0);
            }
            pool.shutdownNow();
            throw new IOException("HTTP 出口启动失败：" + error.getMessage(), error);
        }
        this.server = created;
        this.executor = pool;
        this.actualPort = created.getAddress().getPort();
    }

    /** 设置水印服务与变体路径；传 null 关闭变体路由。 */
    public synchronized void setWatermark(WatermarkService service, String path) {
        setWatermark(PackChannel.DEFAULT, service, path);
    }

    public synchronized void setWatermark(PackChannel channel, WatermarkService service, String path) {
        watermarks.put(channel.id(), service);
        Publication publication = publications.get(channel.id());
        String normalized = path == null ? "/pack/v/" : path.trim();
        if (normalized.isEmpty()) {
            normalized = "/pack/v/";
        }
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (!normalized.endsWith("/")) {
            normalized = normalized + "/";
        }
        this.variantPath = normalized;
        if (service != null && publication != null) {
            service.reset(publication.file(), publication.sha1());
        }
    }

    public synchronized void retire(String id) {
        publications.remove(id);
        watermarks.remove(id);
    }

    public synchronized WatermarkService watermark() {
        return watermarks.get("default");
    }

    public String variantPath() {
        return variantPath;
    }

    /** 生成某个变体的绝对地址；baseUrl 为空时退回相对路径。 */
    public String variantUrl(String sha1) {
        return variantUrl(PackChannel.DEFAULT, sha1);
    }

    private String variantPrefix(String id) {
        return "default".equals(id) ? variantPath : variantPath + id + "/";
    }

    public synchronized String variantUrl(PackChannel channel, String sha1) {
        String path = variantPrefix(channel.id()) + (sha1 == null ? "" : sha1);
        Publication selected = publications.get(channel.id());
        String base = selected == null ? "" : selected.url();
        if (base == null || base.isBlank()) {
            return path;
        }
        try {
            java.net.URI uri = java.net.URI.create(base);
            if (uri.getScheme() != null && uri.getAuthority() != null) {
                String prefix = "";
                String publicPath = uri.getRawPath();
                String route = channel.path(selected.sha1());
                if (publicPath.endsWith(route)) {
                    prefix = publicPath.substring(0, publicPath.length() - route.length());
                } else if (publicPath.endsWith(urlPath)) {
                    prefix = publicPath.substring(0, publicPath.length() - urlPath.length());
                }
                if ("/".equals(prefix)) {
                    prefix = "";
                }
                String full = prefix + (path.startsWith("/") ? path : "/" + path);
                return uri.getScheme() + "://" + uri.getRawAuthority() + full + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            }
        } catch (IllegalArgumentException ignored) {
            // 配置里的 public-url 不是合法 URI 时按相对路径下发
        }
        return path;
    }

    private String routeId(String path) {
        int start = path.startsWith(variantPath) ? variantPath.length()
                : path.startsWith("/packs/") ? "/packs/".length() : -1;
        int end = start < 0 ? -1 : path.indexOf('/', start);
        return end < 0 ? "default" : path.substring(start, end);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                headers.set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            Publication selected;
            FileChannel opened;
            WatermarkService.Variant variant;
            boolean immutable;
            // 选路与打开句柄之间不能切版或清理旧文件。网络传输在锁外进行。
            synchronized (this) {
                String id = routeId(path);
                selected = publications.get(id);
                if (selected == null) {
                    exchange.sendResponseHeaders("default".equals(id) ? 503 : 404, -1);
                    return;
                }
                WatermarkService service = watermarks.get(id);
                boolean marked = service != null && service.enabled();
                String prefix = variantPrefix(id);
                variant = marked && path.startsWith(prefix) ? service.find(path.substring(prefix.length())) : null;
                immutable = !selected.sha1().isEmpty() && path.equals("/packs/" + id + "/" + selected.sha1() + ".zip");
                boolean alias = "default".equals(id) && urlPath.equals(path);
                if (selected.file() == null || (marked ? variant == null : !immutable && !alias)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                try {
                    opened = FileChannel.open(selected.file(), StandardOpenOption.READ);
                } catch (java.nio.file.NoSuchFileException missing) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
            }
            try (FileChannel channel = opened) {
                long size = channel.size();
                String digest = selected.sha1();
                if (selected.file().equals(zipFile)) {
                    // 仅兼容独立使用的可变文件出口，读同一个句柄以识别外部替换。
                    String actual = sha1Of(channel);
                    if (immutable && !actual.equals(digest)) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    if (!actual.equals(selected.originalDigest())) digest = actual;
                }
                if (variant != null) {
                    if (size != variant.baseSize() || !digest.equals(selected.sha1())) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    size += variant.comment().length;
                    digest = variant.sha1();
                }
                String current = Sha1Hex.quote(digest);
                headers.set("ETag", current);
                headers.set("Cache-Control", immutable ? "public, max-age=31536000, immutable" : "no-cache");
                headers.set("X-Content-Type-Options", "nosniff");
                String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
                if (ifNoneMatch != null && matchesEtag(ifNoneMatch, current)) {
                    exchange.sendResponseHeaders(304, -1);
                    return;
                }
                if (!acquireSlot()) {
                    headers.set("Cache-Control", "no-store");
                    headers.set("Retry-After", "1");
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                try {
                    exchange.getResponseHeaders().set("Content-Type", "application/zip");
                    if ("HEAD".equals(method)) {
                        exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
                        exchange.sendResponseHeaders(200, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(200, size);
                    try (OutputStream out = exchange.getResponseBody()) {
                        WritableByteChannel target = Channels.newChannel(out);
                        if (variant == null) {
                            writeRange(channel, target, 0L, size);
                        } else {
                            long prefix = variant.baseSize() - 2L;
                            writeRange(channel, target, 0L, prefix);
                            byte[] comment = variant.comment();
                            byte[] tail = new byte[2 + comment.length];
                            tail[0] = (byte) (comment.length & 0xFF);
                            tail[1] = (byte) ((comment.length >>> 8) & 0xFF);
                            System.arraycopy(comment, 0, tail, 2, comment.length);
                            egress.acquire(tail.length);
                            target.write(ByteBuffer.wrap(tail));
                        }
                    }
                } finally {
                    slots.release();
                }
            }
        }
    }

    private void writeRange(FileChannel channel, WritableByteChannel target, long position, long length) throws IOException {
        long end = position + length;
        while (position < end) {
            int want = (int) Math.min((long) TRANSFER_CHUNK, end - position);
            egress.acquire(want);
            long moved;
            try {
                moved = channel.transferTo(position, want, target);
            } catch (IOException error) {
                egress.refund(want);
                throw error;
            }
            if (moved <= 0) {
                egress.refund(want);
                LOGGER.fine("客户端提前关闭，剩余 " + (end - position) + " 字节未发送");
                return;
            }
            egress.refund(want - (int) moved);
            position += moved;
        }
    }

    private boolean acquireSlot() {
        try {
            return slots.tryAcquire(SLOT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 全局限速：按字节预约发送时刻，锁内只记账、锁外睡，避免把所有 HTTP 线程串成一条。 */
    private static final class TokenBucket {

        private final double bytesPerSecond;
        private long nextFreeNanos = System.nanoTime();

        TokenBucket(long bytesPerSecond) {
            this.bytesPerSecond = Math.max(0L, bytesPerSecond);
        }

        void acquire(int bytes) {
            if (bytesPerSecond <= 0 || bytes <= 0) {
                return;
            }
            long waitNanos;
            synchronized (this) {
                long now = System.nanoTime();
                if (nextFreeNanos < now) {
                    nextFreeNanos = now;
                }
                waitNanos = nextFreeNanos - now;
                nextFreeNanos += (long) Math.ceil(bytes / bytesPerSecond * 1_000_000_000.0);
            }
            sleep(waitNanos);
        }

        /** 实际只传出更少字节时退回额度，避免一个早断的连接让后面的人白等。 */
        void refund(int bytes) {
            if (bytesPerSecond <= 0 || bytes <= 0) {
                return;
            }
            synchronized (this) {
                long now = System.nanoTime();
                nextFreeNanos = Math.max(now, nextFreeNanos - (long) Math.ceil(bytes / bytesPerSecond * 1_000_000_000.0));
            }
        }

        private static void sleep(long waitNanos) {
            if (waitNanos <= 0) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(waitNanos);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 按 RFC 9110 逐个比对 If-None-Match：支持逗号分隔、W/ 前缀与通配符 *。 */
    private static boolean matchesEtag(String header, String etag) {
        if (etag.isEmpty()) {
            return false;
        }
        for (String part : header.split(",")) {
            String value = part.trim();
            if (value.equals("*")) {
                return true;
            }
            if (value.startsWith("W/")) {
                value = value.substring(2).trim();
            }
            if (value.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    private static String sha1Of(FileChannel channel) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            ByteBuffer buffer = ByteBuffer.allocate(TRANSFER_CHUNK);
            while (channel.read(buffer) > 0) {
                digest.update(buffer.flip());
                buffer.clear();
            }
            return Hashing.hex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    public synchronized void publish(String url, String sha1) {
        prepare(PackChannel.DEFAULT, url, sha1, true).run();
    }

    synchronized Runnable prepare(String url, String sha1) {
        return prepare(PackChannel.DEFAULT, url, sha1);
    }

    synchronized Runnable prepare(PackChannel channel, String url, String sha1) {
        Publication publication = publications.get(channel.id());
        // 冷启动可选的旧别名必须在替换前关闭，避免它跟随尚未提交的文件。
        if (publication != null && zipFile.equals(publication.file())) publications.remove(channel.id());
        return prepare(channel, url, sha1, false);
    }

    private Runnable prepare(PackChannel channel, String url, String sha1, boolean allowAlias) {
        String digest = sha1 == null ? "" : sha1.toLowerCase(Locale.ROOT);
        Path file = null;
        String original = "";
        if (!digest.isBlank()) {
            if (Sha1Hex.toBytes(digest) == null) throw new IllegalArgumentException("无效的 SHA-1");
            file = channel.file(zipFile.toAbsolutePath().getParent(), digest);
            if (!Files.isRegularFile(file)) {
                if (!allowAlias) throw new IllegalStateException("找不到已校验的资源包：" + digest);
                file = zipFile;
                try {
                    original = Hashing.sha1Hex(file);
                } catch (IOException error) {
                    throw new java.io.UncheckedIOException(error);
                }
            }
        }
        Publication next = new Publication(file, url == null ? "" : url, digest, original);
        WatermarkService service = watermarks.get(channel.id());
        Runnable reset = service == null ? null : service.prepareReset(file, digest);
        return () -> {
            synchronized (this) {
                if (reset != null) reset.run();
                publications.put(channel.id(), next);
            }
        };
    }

    /** 实际监听的端口；未启动时为 -1。 */
    public int port() {
        return actualPort;
    }

    /** 配置里的路径，例如 /pack/merged.zip。 */
    public String urlPath() {
        return urlPath;
    }

    /** 配置里的绑定地址。 */
    public String bind() {
        return bind;
    }

    /** 最近一次发布的摘要；状态页用来对照。 */
    public synchronized String sha1() {
        Publication value = publications.get("default");
        return value == null ? "" : value.sha1();
    }

    /** 最近一次发布的下载地址，仅用于状态显示。 */
    public synchronized String lastUrl() {
        Publication value = publications.get("default");
        return value == null ? "" : value.url();
    }

    public boolean running() {
        return server != null;
    }

    /** 因线程池队列已满被拒绝的连接数。 */
    public long rejectedRequests() {
        return rejected.get();
    }

    @Override
    public synchronized void close() {
        HttpServer current = server;
        server = null;
        if (current != null) {
            current.stop(0);
        }
        ExecutorService pool = executor;
        executor = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        actualPort = -1;
    }
}
