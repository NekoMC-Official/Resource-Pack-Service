package moe.nekomc.resourcepack.merge;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import moe.nekomc.resourcepack.core.ZipSource;

/** 合并时使用同一轮构建的来源和图标快照。 */
public interface Merger {

    MergeResult merge(List<ZipSource> sources, int formatOverride, String description, Path stagingFile)
            throws IOException;

    default MergeResult merge(List<ZipSource> sources, int formatOverride, String description, Path stagingFile,
                              Path packIcon) throws IOException {
        if (packIcon != null) throw new MergeUnavailableException("当前合并器不支持 pack-icon");
        return merge(sources, formatOverride, description, stagingFile);
    }
}
