package moe.nekomc.resourcepack.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Paths;
import moe.nekomc.resourcepack.platform.BukkitConfigSource;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

/** provider.announce-required 的三态解析：缺省跟随 provider.required，显式值覆盖。 */
class RpsConfigAnnounceRequiredTest {

    private static RpsConfig load(Boolean required, Boolean announceRequired) {
        YamlConfiguration config = new YamlConfiguration();
        if (required != null) {
            config.set("provider.required", required);
        }
        if (announceRequired != null) {
            config.set("provider.announce-required", announceRequired);
        }
        return RpsConfig.load(new BukkitConfigSource(config), Paths.get("."), null);
    }

    @Test
    void nativeSectionsPreserveChannelKeysAndUuidMapping() throws Exception {
        var config = new YamlConfiguration();
        var id = java.util.UUID.randomUUID();
        config.loadFromString("""
                channels:
                  demo:
                    uuid: '%s'
                    required: true
                    sources: [{id: demo, path: demo.zip}]
                reconcile:
                  managed-channels: {demo: '%s'}
                """.formatted(id, id));
        var plan = RpsConfig.loadChannels(new BukkitConfigSource(config), Paths.get("."), null);
        var demo = plan.getActive().get("demo");
        assertEquals(id, demo.getChannel().uuid());
        assertEquals(true, demo.announceRequired());
        assertEquals("demo", demo.sources().getFirst().id());
        assertEquals(java.util.Set.of(id), plan.getManaged());
    }

    @Test
    void appearanceInheritsNullAndRejectsNonStrings() throws Exception {
        var yaml = new YamlConfiguration();
        yaml.loadFromString("""
                merge: {pack-icon: global.png, description: global}
                channels:
                  a: {pack-icon: local.png, description: local}
                  b: {pack-icon: ''}
                  c: {pack-icon: null, description: null}
                  d: {description: ''}
                """);
        var source = new BukkitConfigSource(yaml);
        var channels = RpsConfig.loadChannels(source, Paths.get("."), null).getActive();
        assertEquals("local.png", channels.get("a").packIcon());
        assertEquals("local", channels.get("a").description());
        assertEquals("", channels.get("b").packIcon());
        assertEquals("global", channels.get("b").description());
        assertEquals("global.png", channels.get("c").packIcon());
        assertEquals("global", channels.get("c").description());
        assertEquals("", channels.get("d").description());
        for (String key : java.util.List.of("merge.pack-icon", "channels.a.pack-icon", "channels.a.description")) {
            yaml.set(key, 1);
            assertThrows(IllegalArgumentException.class, () -> RpsConfig.loadChannels(source, Paths.get("."), null));
            yaml.set(key, null);
        }
    }

    @Test
    void eventKeepsLegacyConstructorAndReportsCustomIdentity() {
        var player = java.util.UUID.randomUUID();
        var status = moe.nekomc.resourcepack.api.PackStatus.LOADED;
        var legacy = new moe.nekomc.resourcepack.api.PackStatusEvent(player, status, "hash");
        assertEquals("default", legacy.channel());
        assertEquals(moe.nekomc.resourcepack.pack.PackChannel.DEFAULT.uuid(), legacy.packUuid());
        var id = java.util.UUID.randomUUID();
        var event = new moe.nekomc.resourcepack.api.PackStatusEvent(player, status, "hash", "extra", id);
        assertEquals("extra", event.channel());
        assertEquals(id, event.packUuid());
        assertEquals(legacy.playerId(), event.playerId());
        assertEquals(legacy.status(), event.status());
        assertEquals(legacy.sha1(), event.sha1());
    }

    @Test
    void missingKeyFollowsRequired() {
        assertEquals(true, load(true, null).announceRequired());
        assertEquals(true, load(true, null).required());
        assertEquals(false, load(false, null).announceRequired());
        assertEquals(false, load(null, null).announceRequired());
    }

    @Test
    void explicitFalseOverridesRequired() {
        RpsConfig config = load(true, false);
        assertEquals(true, config.required());
        assertEquals(false, config.announceRequired());
    }

    @Test
    void explicitTrueDoesNotChangeRequired() {
        RpsConfig config = load(false, true);
        assertEquals(false, config.required());
        assertEquals(true, config.announceRequired());
    }
}
