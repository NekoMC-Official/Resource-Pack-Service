package moe.nekomc.resourcepack.delivery;

import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;

public interface ChannelDelivery extends PackDelivery, AutoCloseable {
    PackTarget current();
    /** 已在玩家线程上，直接提交给本通道的回执队列。 */
    int pushNow(UUID player, PackTarget publication, PackTarget target);
    PackStatus status(UUID player);
    void setWatermark(WatermarkService watermark);
    @Override void close();
}
