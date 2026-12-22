package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.platform.BukkitConfigSource;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.junit.jupiter.api.Test;

class PackPusherTest {
    @Test
    void optionalClientPromptStillEnforcesServerRequirement() {
        var yaml = new YamlConfiguration();
        yaml.set("provider.required", true);
        yaml.set("provider.announce-required", false);
        var source = new BukkitConfigSource(yaml);
        var config = RpsConfig.load(source, Path.of("."), null);
        assertFalse(config.announceRequired());
        for (var status : Status.values()) {
            boolean reject = switch (status) {
                case DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD, INVALID_URL -> true;
                default -> false;
            };
            assertEquals(reject, PackReceipts.mustDisconnect(config.required(), PackPusher.mapStatus(status)), status.name());
        }
    }
}
