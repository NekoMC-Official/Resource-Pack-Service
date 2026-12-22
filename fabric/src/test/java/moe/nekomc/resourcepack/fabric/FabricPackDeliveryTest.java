package moe.nekomc.resourcepack.fabric;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.Map;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket.Action;
import org.junit.jupiter.api.Test;

class FabricPackDeliveryTest {
    @Test
    void optionalClientPromptStillEnforcesServerRequirement() {
        var source = new FabricConfigSource(Map.of("provider",
                Map.of("required", true, "announce-required", false)));
        var config = RpsConfig.load(source, Path.of("."), null);
        assertFalse(config.announceRequired());
        for (var status : Action.values()) {
            boolean reject = switch (status) {
                case DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD, INVALID_URL -> true;
                default -> false;
            };
            assertEquals(reject, PackReceipts.mustDisconnect(config.required(), FabricPackDelivery.mapStatus(status)), status.name());
        }
    }
}
