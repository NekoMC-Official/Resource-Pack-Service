package moe.nekomc.resourcepack.delivery;

import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;

public interface ChannelDelivery extends PackDelivery, AutoCloseable {
    PackTarget current();
    PackStatus status(UUID player);
    void setWatermark(WatermarkService watermark);
    @Override void close();
}
