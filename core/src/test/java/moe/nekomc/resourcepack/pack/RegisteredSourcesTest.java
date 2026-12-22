package moe.nekomc.resourcepack.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import moe.nekomc.resourcepack.api.PackSource;
import moe.nekomc.resourcepack.core.SourceRegistry;
import org.junit.jupiter.api.Test;

class RegisteredSourcesTest {

    private final SourceRegistry registry = new SourceRegistry();
    private final List<Boolean> rebuilds = new ArrayList<>();

    private RegisteredSources service() {
        return new RegisteredSources(() -> registry, new Host() {
            @Override
            public void rebuild(boolean announce) {
                rebuilds.add(announce);
            }

            @Override
            public HostStatus status() {
                return new HostStatus(7, "https://cdn.example.com/merged.zip?v=7", "abc");
            }

            @Override
            public int push(UUID player, boolean force) {
                return 1;
            }
        });
    }

    private static PackSource source(String id, String file, int priority) {
        Path path = Paths.get(file);
        return new PackSource() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public Path file() {
                return path;
            }

            @Override
            public int priority() {
                return priority;
            }
        };
    }

    @Test
    void registerFeedsRegistryAndTriggersRebuild() {
        RegisteredSources service = service();
        assertTrue(service.register(source("yourplugin", "packs/a.zip", 10)));
        assertEquals(List.of("yourplugin"), registry.ordered().stream().map(PackSource::id).toList());
        assertNotNull(registry.get("yourplugin"));
        assertEquals(10, registry.get("yourplugin").priority());
        assertEquals(List.of(false), rebuilds);
        assertEquals(7, service.version());
        assertEquals("abc", service.sha1());
        assertEquals(1, service.push(UUID.randomUUID(), false));
    }

    @Test
    void emptyBatchDoesNotMutateOrRequestRebuild() {
        assertFalse(service().batch(List.of(), Set.of()));
        var cached = service().batchAndRebuildAsync(List.of(), Set.of(), false);
        assertTrue(cached.isDone());
        assertEquals("abc", cached.join().sha1());
        assertTrue(rebuilds.isEmpty());
        assertEquals(0, registry.revision());
        service().batchAndRebuildAsync(List.of(), Set.of(), true).join();
        assertEquals(List.of(true), rebuilds);
    }

    @Test
    void rejectsIncompleteSource() {
        RegisteredSources service = service();
        assertFalse(service.register(null));
        assertTrue(registry.all().isEmpty());
        assertTrue(rebuilds.isEmpty());
    }

    @Test
    void unregisterRemovesAndRebuilds() {
        RegisteredSources service = service();
        service.register(source("a", "packs/a.zip", 1));
        rebuilds.clear();
        assertTrue(service.unregister("a"));
        assertFalse(service.unregister("a"));
        assertTrue(registry.all().isEmpty());
        assertEquals(List.of(false), rebuilds);
    }

    @Test
    void reapplyRestoresIntoFreshRegistry() {
        RegisteredSources service = service();
        service.register(source("a", "packs/a.zip", 1));
        SourceRegistry fresh = new SourceRegistry();
        assertEquals(1, service.reapply(fresh));
        assertEquals(List.of("a"), fresh.all().stream().map(PackSource::id).toList());
        assertEquals(Set.of("a"), service.sourceIds());
    }

    @Test
    void dynamicOwnershipSurvivesReloadAndRejectsInvalidBatchesAtomically() {
        RegisteredSources service = service();
        PackSource configured = source("a", "config.zip", 1);
        PackSource override = source("a", "dynamic.zip", 2);
        registry.put(configured);
        assertFalse(service.unregister("a"));
        assertEquals(configured, registry.get("a"));
        assertTrue(service.batch(List.of(override, source("b", "b.zip", 3)), Set.of()));
        assertEquals(List.of(false), rebuilds);
        assertEquals(override, registry.get("a"));
        assertFalse(service.batch(List.of(source("c", "c.zip", 0), source("", "x", 0)), Set.of("a")));
        assertFalse(service.batch(List.of(override), Set.of("a")));
        assertEquals(Set.of("a", "b"), service.sourceIds());
        assertEquals(override, registry.get("a"));
        PackSource fresh = source("a", "new.zip", 1);
        registry.replaceConfig(List.of(fresh));
        assertEquals(override, registry.get("a"));
        assertTrue(service.unregister("a"));
        assertEquals(fresh, registry.get("a"));
        assertFalse(service.unregister("a"));
        assertEquals(List.of(false, false), rebuilds);
    }

    @Test
    void readersNeverSeePartialBatches() throws Exception {
        RegisteredSources service = service();
        var pairs = List.of(List.of(source("a", "a", 0), source("b", "b", 0)),
                List.of(source("c", "c", 0), source("d", "d", 0)));
        var ids = List.of(Set.of("a", "b"), Set.of("c", "d"));
        service.batch(pairs.getFirst(), Set.of());
        var writer = java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 5000; i++) service.batch(pairs.get(i % 2), ids.get(1 - i % 2));
        });
        do {
            assertTrue(pairs.contains(registry.ordered()));
            assertTrue(ids.contains(service.sourceIds()));
        } while (!writer.isDone());
        writer.get();
    }
}
