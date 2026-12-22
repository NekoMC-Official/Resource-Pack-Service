package moe.nekomc.resourcepack.pack;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

/** 通道身份及其在输出目录和下载地址里的固定位置。 */
public record PackChannel(String id, UUID uuid) {
    public static final PackChannel DEFAULT = new PackChannel("default");

    public PackChannel {
        if (id == null || !id.matches("[a-z0-9_-]+")) throw new IllegalArgumentException("非法通道名：" + id);
        if (uuid == null) uuid = UUID.nameUUIDFromBytes(("rps:channel:" + id).getBytes(StandardCharsets.UTF_8));
    }

    public PackChannel(String id) {
        this(id, null);
    }

    public String path(String sha1) {
        return "/packs/" + id + "/" + sha1 + ".zip";
    }

    public Path file(Path output, String sha1) {
        if (!sha1.matches("[0-9a-f]{40}")) throw new IllegalArgumentException("非法文件摘要");
        return directory(output).resolve(sha1 + ".zip");
    }

    public Path directory(Path output) {
        return output.resolve("packs").resolve(id);
    }

    public static URI publicAddress(String base) {
        String message = "delivery.http.public-url 必须是有效的 HTTP(S) 绝对地址";
        URI uri;
        try {
            uri = URI.create(base.trim());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(message, error);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(message);
        }
        return uri;
    }

    /** public-url 可以是带代理前缀的旧下载地址，也可以是目录。保留原始查询串。 */
    public String url(String base, String route, String sha1) {
        if (base == null || base.isBlank() || sha1 == null || sha1.isBlank()) {
            return "";
        }
        URI uri = publicAddress(base);
        String prefix = uri.getRawPath();
        if (!route.startsWith("/")) {
            route = "/" + route;
        }
        if (prefix.endsWith(route)) {
            prefix = prefix.substring(0, prefix.length() - route.length());
        } else if (prefix.endsWith(".zip")) {
            prefix = prefix.substring(0, prefix.lastIndexOf('/') + 1);
        }
        if (prefix.endsWith("/")) {
            prefix = prefix.substring(0, prefix.length() - 1);
        }
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        return origin + prefix + path(sha1) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }
}
