package moe.nekomc.resourcepack.delivery;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 每玩家资源包变体：只在 zip 末尾追加 EOCD 注释，条目、CRC、偏移都不动。
 *
 * <p>关闭时 {@link #enabled()} 为 false，调用方走原来的单包路径，不产生任何额外计算。</p>
 */
public final class WatermarkService {

    public static final int COMMENT_BYTES = 32;
    private static final String HMAC = "HmacSHA256";
    private static final int LEDGER_LIMIT = 100_000;

    public record Variant(String sha1, byte[] comment, long baseSize) {
    }

    public record Issued(String sha1, UUID player, String name, long at, String baseSha1) {
    }

    private record Base(Path path, String sha1, long size, java.nio.file.attribute.FileTime modified, MessageDigest prefix) {
    }

    private final Path dataFolder;
    private final Logger logger;
    private final String mode;
    private final byte[] secret;
    private final long ledgerMaxBytes;
    private final ConcurrentHashMap<String, Variant> variants = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Issued> issued = new ConcurrentHashMap<>();
    private final Object ledgerLock = new Object();
    private volatile Base base;

    public WatermarkService(Path dataFolder, String mode, String configuredSecret, long ledgerMaxBytes, Logger logger) {
        this.dataFolder = dataFolder;
        this.logger = logger;
        this.mode = "comment".equalsIgnoreCase(mode == null ? "" : mode.trim()) ? "comment" : "off";
        this.ledgerMaxBytes = Math.max(1024L, ledgerMaxBytes);
        this.secret = loadSecret(configuredSecret);
        if ("comment".equals(this.mode)) {
            loadLedger();
        }
    }

    public boolean enabled() {
        return "comment".equals(mode) && base != null;
    }

    public String mode() {
        return mode;
    }

    public int issuedCount() {
        return issued.size();
    }

    /** 合成包发布后调用：缓存前缀摘要，清空上一版变体。 */
    public synchronized void reset(Path path, String sha1) {
        prepareReset(path, sha1).run();
    }

    Runnable prepareReset(Path path, String sha1) {
        Base next = readBase(path, sha1);
        return () -> {
            synchronized (this) {
                variants.clear();
                base = next;
            }
        };
    }

    private Base readBase(Path path, String sha1) {
        if (!"comment".equals(mode) || path == null || sha1 == null || sha1.isBlank()) {
            return null;
        }
        try {
            long size = Files.size(path);
            if (size < 22) {
                logger.warning("水印已关闭：合成包小于 22 字节，无法追加 EOCD 注释");
                return null;
            }
            byte[] signature = new byte[4];
            try (InputStream input = Files.newInputStream(path)) {
                long skip = size - 22;
                while (skip > 0) {
                    long moved = input.skip(skip);
                    if (moved <= 0) {
                        if (input.read() < 0) {
                            throw new IOException("合成包读取 EOCD 签名时提前结束");
                        }
                        moved = 1;
                    }
                    skip -= moved;
                }
                if (input.readNBytes(signature, 0, 4) != 4) {
                    throw new IOException("合成包读取 EOCD 签名不完整");
                }
            }
            if (signature[0] != 'P' || signature[1] != 'K' || signature[2] != 5 || signature[3] != 6) {
                logger.warning("水印已关闭：合成包末尾不是 EOCD 签名，无法安全追踪");
                return null;
            }
            byte[] tail = new byte[2];
            try (InputStream input = Files.newInputStream(path)) {
                long skip = size - 2;
                while (skip > 0) {
                    long moved = input.skip(skip);
                    if (moved <= 0) {
                        if (input.read() < 0) {
                            throw new IOException("合成包在读取 EOCD 注释长度时提前结束");
                        }
                        moved = 1;
                    }
                    skip -= moved;
                }
                if (input.read(tail) != 2 || tail[0] != 0 || tail[1] != 0) {
                    logger.warning("水印已关闭：合成包 EOCD 已有注释，无法安全追加");
                    return null;
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-1");
                copyPrefix(path, size - 2, digest);
                return new Base(path, sha1, size, Files.getLastModifiedTime(path), digest);
            }
        } catch (Exception error) {
            logger.warning("水印初始化失败，按明包下发：" + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage()));
            return null;
        }
    }

    /** 取玩家的变体；同一基础包与 UUID 的结果固定。 */
    public synchronized Variant variantFor(UUID player, String name) {
        Base current = base;
        if (current == null || player == null) {
            return null;
        }
        byte[] comment = commentFor(current, player);
        String sha1 = variantSha1(current, comment);
        Variant variant = new Variant(sha1, comment, current.size);
        variants.putIfAbsent(sha1, variant);
        return variant;
    }

    /** 真正下发时登记；只解析地址、没发出去的变体不会进台账。 */
    public synchronized void record(UUID player, String name, String sha1) {
        if (!"comment".equals(mode) || player == null || sha1 == null || sha1.isBlank()) {
            return;
        }
        Base current = base;
        Variant variant = variants.get(sha1);
        if (current == null || variant == null || !baseMatches(current)) {
            return;
        }
        if (!variantSha1(current, variant.comment()).equals(sha1)) {
            return;
        }
        recordIssued(new Issued(sha1, player, name == null ? "" : name, System.currentTimeMillis(), current.sha1));
    }

    public synchronized Variant find(String sha1) {
        if (sha1 == null || sha1.isBlank()) {
            return null;
        }
        Base current = base;
        if (current == null || !baseMatches(current)) {
            return null;
        }
        Variant cached = variants.get(sha1);
        if (cached != null) {
            return cached;
        }
        Issued record = issued.get(sha1);
        if (record == null || !current.sha1.equals(record.baseSha1())) {
            return null;
        }
        byte[] comment = commentFor(current, record.player());
        if (!variantSha1(current, comment).equals(sha1)) {
            return null;
        }
        Variant variant = new Variant(sha1, comment, current.size);
        variants.putIfAbsent(sha1, variant);
        return variant;
    }

    /** 基础包被替换（大小或时间戳变化）后，旧变体不能再按旧的尾偏移发送。 */
    private boolean baseMatches(Base current) {
        try {
            return Files.size(current.path()) == current.size()
                && Files.getLastModifiedTime(current.path()).equals(current.modified());
        } catch (IOException error) {
            return false;
        }
    }

    public Optional<Issued> lookup(String sha1) {
        if (sha1 == null || sha1.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(issued.get(sha1));
    }

    private byte[] commentFor(Base current, UUID player) {
        byte[] id = hmac("id|" + player, 8);
        byte[] comment = new byte[COMMENT_BYTES];
        comment[0] = 1;
        System.arraycopy(id, 0, comment, 1, id.length);
        byte[] mac = hmac("issue|" + current.sha1 + "|" + player + "|1|" + hex(id), COMMENT_BYTES - 1 - id.length);
        System.arraycopy(mac, 0, comment, 1 + id.length, mac.length);
        return comment;
    }

    private String variantSha1(Base current, byte[] comment) {
        try {
            MessageDigest digest;
            try {
                synchronized (current.prefix()) {
                    digest = (MessageDigest) current.prefix().clone();
                }
            } catch (CloneNotSupportedException unsupported) {
                digest = MessageDigest.getInstance("SHA-1");
                copyPrefix(current.path(), current.size() - 2, digest);
            }
            digest.update((byte) (comment.length & 0xFF));
            digest.update((byte) ((comment.length >>> 8) & 0xFF));
            digest.update(comment);
            return hex(digest.digest());
        } catch (Exception error) {
            throw new IllegalStateException("计算水印摘要失败", error);
        }
    }

    private static void copyPrefix(Path path, long length, MessageDigest digest) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[64 * 1024];
            long left = length;
            while (left > 0) {
                int read = input.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) {
                    throw new IOException("合成包在计算水印摘要时被截断");
                }
                digest.update(buffer, 0, read);
                left -= read;
            }
        }
    }

    private byte[] hmac(String text, int length) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            byte[] full = mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] result = new byte[length];
            System.arraycopy(full, 0, result, 0, Math.min(length, full.length));
            return result;
        } catch (Exception error) {
            throw new IllegalStateException("水印 HMAC 失败", error);
        }
    }

    private byte[] loadSecret(String configured) {
        if (!"comment".equals(mode)) {
            return new byte[32];
        }
        String value = configured == null ? "" : configured.trim();
        if (!value.isEmpty()) {
            return value.getBytes(StandardCharsets.UTF_8);
        }
        Path file = dataFolder == null ? null : dataFolder.resolve("watermark.secret");
        try {
            if (file != null && Files.isRegularFile(file)) {
                String saved = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty()) {
                    return saved.getBytes(StandardCharsets.UTF_8);
                }
            }
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            if (file != null) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, encoded, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                logger.info("已生成水印密钥：" + file);
            }
            return encoded.getBytes(StandardCharsets.UTF_8);
        } catch (IOException error) {
            logger.warning("读取/生成水印密钥失败，本次使用进程内随机密钥：" + error.getMessage());
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            return random;
        }
    }

    private void loadLedger() {
        Path file = ledgerPath();
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            int count = 0;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (count++ >= LEDGER_LIMIT) {
                    break;
                }
                String[] parts = line.split("\t", -1);
                if (parts.length != 5) {
                    continue;
                }
                try {
                    UUID player = UUID.fromString(parts[1]);
                    String name = new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8);
                    long at = Long.parseLong(parts[3]);
                    issued.put(parts[0], new Issued(parts[0], player, name, at, parts[4]));
                } catch (RuntimeException ignored) {
                    // 单行损坏不影响其它记录。
                }
            }
        } catch (IOException error) {
            logger.warning("读取水印台账失败：" + error.getMessage());
        }
    }

    private void recordIssued(Issued record) {
        if (issued.size() >= LEDGER_LIMIT) {
            return;
        }
        if (issued.putIfAbsent(record.sha1(), record) != null) {
            return;
        }
        Path file = ledgerPath();
        if (file == null) {
            return;
        }
        String line = record.sha1() + "\t" + record.player() + "\t"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(record.name().getBytes(StandardCharsets.UTF_8))
                + "\t" + record.at() + "\t" + record.baseSha1() + "\n";
        synchronized (ledgerLock) {
            try {
                Files.createDirectories(file.getParent());
                if (Files.isRegularFile(file) && Files.size(file) > ledgerMaxBytes) {
                    Files.move(file, file.resolveSibling(file.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
                }
                Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException error) {
                logger.warning("写入水印台账失败：" + error.getMessage());
            }
        }
    }

    private Path ledgerPath() {
        return dataFolder == null ? null : dataFolder.resolve("watermarks.tsv");
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value >>> 4) & 0xF, 16));
            text.append(Character.forDigit(value & 0xF, 16));
        }
        return text.toString();
    }
}
