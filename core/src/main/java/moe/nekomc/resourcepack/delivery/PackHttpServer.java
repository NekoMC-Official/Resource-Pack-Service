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
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * 只提供固定一个文件的 HTTP 出口（JDK 内置 HttpServer）。
 *
 * <p>没有路由、没有目录、没有参数：请求路径必须与构造时给的路径完全一致，其余一律 404，
 * 因此天然不存在路径穿越。带 ETag / If-None-Match，同一版本重复请求只花一个 304。</p>
 */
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
    // 同一个文件的摘要只算一次：并发冷启动不会各自把整包读一遍。
    private final ConcurrentHashMap<String, CompletableFuture<String>> etagComputing = new ConcurrentHashMap<>();

    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile int actualPort = -1;
    private volatile EtagEntry etagEntry = new EtagEntry("", "");
    private volatile String publishedSha1 = "";
    private volatile String lastUrl = "";
    private volatile WatermarkService watermark;
    private volatile String variantPath = "/pack/v/";

    /** 摘要缓存的键值对：一起替换，读者不会看到「新 key + 旧 value」。 */
    private record EtagEntry(String key, String value) {
    }

    public PackHttpServer(Path zipFile, String bind, int port, String urlPath) {
        this(zipFile, bind, port, urlPath, DEFAULT_MAX_CONCURRENT, 0L);
    }

    /**
     * @param maxConcurrent 同时在途的下载上限，占满时新请求直接 503
     * @param egressBytesPerSecond 全局限速（字节/秒），0 表示不限
     */
    public PackHttpServer(
            Path zipFile, String bind, int port, String urlPath, int maxConcurrent, long egressBytesPerSecond) {
        this.zipFile = zipFile;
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
    public void setWatermark(WatermarkService service, String path) {
        this.watermark = service;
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
        if (service != null && !publishedSha1.isEmpty() && zipFile != null) {
            service.reset(zipFile, publishedSha1);
        }
    }

    public WatermarkService watermark() {
        return watermark;
    }

    public String variantPath() {
        return variantPath;
    }

    /** 生成某个变体的绝对地址；baseUrl 为空时退回相对路径。 */
    public String variantUrl(String sha1) {
        String path = variantPath + (sha1 == null ? "" : sha1);
        String base = lastUrl;
        if (base == null || base.isBlank()) {
            return path;
        }
        try {
            java.net.URI uri = java.net.URI.create(base);
            if (uri.getScheme() != null && uri.getAuthority() != null) {
                String prefix = "";
                String publicPath = uri.getPath();
                if (publicPath != null && urlPath != null && publicPath.endsWith(urlPath)) {
                    prefix = publicPath.substring(0, publicPath.length() - urlPath.length());
                }
                if ("/".equals(prefix)) {
                    prefix = "";
                }
                String full = prefix + (path.startsWith("/") ? path : "/" + path);
                return uri.getScheme() + "://" + uri.getAuthority() + full;
            }
        } catch (IllegalArgumentException ignored) {
            // 配置里的 public-url 不是合法 URI 时按相对路径下发
        }
        return path;
    }

    private boolean isVariantPath(String path) {
        return path != null && path.startsWith(variantPath) && path.length() > variantPath.length();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            WatermarkService service = watermark;
            boolean watermarked = service != null && service.enabled();
            boolean variantRequest = watermarked && isVariantPath(rawPath);
            String variantSha1 = variantRequest ? rawPath.substring(variantPath.length()) : "";
            if (variantRequest && (variantSha1.isEmpty() || variantSha1.indexOf('/') >= 0)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!variantRequest && !urlPath.equals(rawPath)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!variantRequest && watermarked) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            Path file = zipFile;
            if (file == null || !Files.isRegularFile(file)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            WatermarkService.Variant variant = null;
            long size;
            String current;
            if (variantRequest) {
                variant = service.find(variantSha1);
                if (variant == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                size = variant.baseSize() + variant.comment().length;
                current = Sha1Hex.quote(variant.sha1());
            } else {
                size = Files.size(file);
                current = etagFor(file);
            }
            if (!current.isEmpty()) {
                exchange.getResponseHeaders().set("ETag", current);
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            if (ifNoneMatch != null && matchesEtag(ifNoneMatch, current)) {
                exchange.sendResponseHeaders(304, -1);
                return;
            }
            if (!acquireSlot()) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            try {
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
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
                }
            } finally {
                slots.release();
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

    /** 按大小与修改时间缓存摘要，避免每次请求都把整包回读一遍。 */
    private String etagFor(Path file) throws IOException {
        String key;
        try {
            key = file + "|" + Files.size(file) + "|" + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException error) {
            return "";
        }
        EtagEntry cached = etagEntry;
        if (cached.key().equals(key)) {
            return cached.value();
        }
        CompletableFuture<String> mine = new CompletableFuture<>();
        CompletableFuture<String> running = etagComputing.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.get(30L, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return "";
            } catch (Exception error) {
                return "";
            }
        }
        try {
            String digest = sha1Of(file);
            String value = digest.isEmpty() ? "" : Sha1Hex.quote(digest);
            if (!value.isEmpty()) {
                // 读失败时不要把空摘要写进缓存，否则这个版本会一直不发 ETag。
                this.etagEntry = new EtagEntry(key, value);
            }
            mine.complete(value);
            return value;
        } catch (RuntimeException error) {
            mine.completeExceptionally(error);
            throw error;
        } finally {
            etagComputing.remove(key, mine);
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

    private static String sha1Of(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            try (var in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder(40);
            for (byte value : digest.digest()) {
                hex.append(String.format(Locale.ROOT, "%02x", value));
            }
            return hex.toString();
        } catch (IOException | NoSuchAlgorithmException exception) {
            return "";
        }
    }

    /** 发布新版本时更新 ETag；url 只用于状态显示。 */
    public void publish(String url, String sha1) {
        this.lastUrl = url == null ? "" : url;
        // 摘要还会给状态页看；ETag 交给 etagFor 按文件实际内容算。
        this.publishedSha1 = sha1 == null ? "" : sha1;
        EtagEntry seeded = new EtagEntry("", "");
        String value = sha1 == null ? "" : sha1.trim();
        if (!value.isEmpty()) {
            try {
                String key = zipFile + "|" + Files.size(zipFile) + "|" + Files.getLastModifiedTime(zipFile).toMillis();
                seeded = new EtagEntry(key, Sha1Hex.quote(value));
            } catch (IOException ignored) {
                // 文件暂时不可读时退回按需计算，不影响发布。
            }
        }
        this.etagEntry = seeded;
        WatermarkService service = this.watermark;
        if (service != null && zipFile != null) {
            service.reset(zipFile, this.publishedSha1);
        }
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
    public String sha1() {
        return publishedSha1;
    }

    /** 最近一次发布的下载地址，仅用于状态显示。 */
    public String lastUrl() {
        return lastUrl;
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
