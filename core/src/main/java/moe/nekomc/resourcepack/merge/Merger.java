package moe.nekomc.resourcepack.merge;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import moe.nekomc.resourcepack.core.ZipSource;

/** 合并时使用同一轮构建的来源和图标快照。 */
public interface Merger {

    default MergeResult merge(List<ZipSource> sources, int formatOverride, String description, Path stagingFile)
            throws IOException {
        return merge(sources, formatOverride, description, stagingFile, null);
    }

    MergeResult merge(List<ZipSource> sources, int formatOverride, String description, Path stagingFile, Path packIcon)
            throws IOException;
}
