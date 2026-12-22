package moe.nekomc.resourcepack.merge;

import java.util.List;
import moe.nekomc.resourcepack.platform.ConfigSource;

public record MergeGuards(List<String> paths, String conflict, Integer target) {
    public static final MergeGuards NONE = new MergeGuards(List.of(), "warn", null);

    public MergeGuards {
        paths = List.copyOf(paths);
        if (paths.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("merge.protect-paths 包含空路径");
        if (paths.stream().anyMatch(path -> path.contains("\\"))) {
            throw new IllegalArgumentException("merge.protect-paths 必须使用 / 分隔路径");
        }
        if (!"warn".equals(conflict) && !"error".equals(conflict)) {
            throw new IllegalArgumentException("merge.protected-conflict 必须是 warn 或 error");
        }
        if (target != null && target <= 0) throw new IllegalArgumentException("merge.target-format 必须是正整数");
    }

    public static MergeGuards load(ConfigSource config) {
        Object raw = config.get("merge.protect-paths");
        if (raw == null) raw = List.of();
        if (!(raw instanceof List<?> list) || !list.stream().allMatch(String.class::isInstance)) {
            throw new IllegalArgumentException("merge.protect-paths 必须是字符串列表");
        }
        String target = config.getString("merge.target-format", null);
        try {
            return new MergeGuards(list.stream().map(String.class::cast).toList(),
                    config.getString("merge.protected-conflict", "warn"), target == null ? null : Integer.valueOf(target));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("merge.target-format 必须是正整数", e);
        }
    }
}
