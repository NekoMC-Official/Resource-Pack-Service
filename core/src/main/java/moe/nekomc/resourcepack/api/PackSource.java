package moe.nekomc.resourcepack.api;

import java.nio.file.Path;
import java.util.List;

/**
 * 本服务的资源包来源标准。
 *
 * <p>任何插件都可以实现这个接口，把自己产出的 zip 交给 Resource Pack Service 统一合并与下发。
 * 实现类应是轻量的值对象：内容变化时重新
 * {@link ResourcePackService#register(PackSource) register} 一次，或调用
 * {@link ResourcePackService#invalidate(String)} 通知服务重建。</p>
 *
 * <p>合并层的规则：{@link #priority()} 越大越靠上层，同名条目由上层覆盖下层；
 * {@code lang/*.json}、{@code sounds.json}、{@code font/}、{@code atlases/} 按 key 深合并；
 * 各来源的 {@code pack.mcmeta} 会被丢弃，由本服务按所有来源的格式交集重建。</p>
 */
public interface PackSource {

    /** 通道内唯一标识，建议用插件名小写；与配置文件里的来源同 id 时以注册的为准。 */
    String id();

    /** 本地 zip 文件；不存在时本次构建会失败并保留上一版合成包。 */
    Path file();

    /** 层序，越大越靠上层。 */
    int priority();

    /** 为 false 时保留登记但不参与合并。 */
    default boolean enabled() {
        return true;
    }

    /** 声明的 sha1，null 或空白时自动计算，其他值必须与文件实际 sha1 一致。 */
    default String sha1() {
        return null;
    }

    /** 占用到的 assets 命名空间，仅用于报告。 */
    default List<String> namespaces() {
        return List.of();
    }

    /**
     * 来源内容的可读版本，仅用于展示与排障，不参与合并顺序。
     *
     * <p>为空表示来源没有声明版本；服务不会据此判断文件是否变化，文件变化仍以
     * sha1 与 mtime 为准。</p>
     */
    default String version() {
        return "";
    }
}
