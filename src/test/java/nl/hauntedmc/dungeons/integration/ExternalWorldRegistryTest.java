package nl.hauntedmc.dungeons.integration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import nl.hauntedmc.dungeons.runtime.instance.DungeonInstance;
import nl.hauntedmc.dungeons.support.RunFixture;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

class ExternalWorldRegistryTest {
    @TempDir Path directory;

    public interface MockWorldManagerService {
        Optional<Object> find(String reference);

        AutoCloseable registerExternalWorld(String worldKey, String owner);
    }

    public interface LegacyWorldManagerService {
        Optional<Object> find(String reference);
    }

    private static final class RecordingWorldManager implements MockWorldManagerService {
        private final Set<String> managed;
        final Map<String, String> activeClaims = new LinkedHashMap<>();
        final AtomicInteger registrations = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();

        RecordingWorldManager(Set<String> managed) {
            this.managed = managed;
        }

        @Override
        public Optional<Object> find(String reference) {
            return this.managed.contains(reference) ? Optional.of("managed") : Optional.empty();
        }

        @Override
        public AutoCloseable registerExternalWorld(String worldKey, String owner) {
            if (this.managed.contains(worldKey)) {
                throw new IllegalArgumentException("World is already managed: " + worldKey);
            }
            if (this.activeClaims.containsKey(worldKey)) {
                throw new IllegalArgumentException("World already claimed: " + worldKey);
            }
            this.registrations.incrementAndGet();
            this.activeClaims.put(worldKey, owner);
            var active = new AtomicBoolean(true);
            return () -> {
                if (active.compareAndSet(true, false)) {
                    this.closes.incrementAndGet();
                    this.activeClaims.remove(worldKey);
                }
            };
        }
    }

    @Test
    void standaloneWithoutServerFeaturesClaimsAndReleasesWithoutWarnings() throws Exception {
        var server = mock(ServerStub.class);
        var plugins = mock(PluginManager.class);
        var logger = mock(Logger.class);
        when(server.getPluginManager()).thenReturn(plugins);
        when(plugins.getPlugin("ServerFeatures")).thenReturn(null);

        try (var registry =
                new ExternalWorldRegistry(
                        server, logger, MockWorldManagerService.class.getName())) {
            AutoCloseable lease = registry.claim("minecraft:crypt_0");
            lease.close();
            lease.close();
        }

        verify(logger, never()).warn(anyString());
        verify(logger, never()).error(anyString());
    }

    @Test
    void claimsWorldsThroughWorldManagerAndResyncsAcrossFeatureReloads() throws Exception {
        var firstGeneration = new RecordingWorldManager(Set.of("minecraft:hub"));
        var secondGeneration = new RecordingWorldManager(Set.of("minecraft:hub"));
        var server = mock(ServerStub.class);
        var plugins = mock(PluginManager.class);
        var services = mock(ServicesManager.class);
        var features = mock(Plugin.class);
        var logger = mock(Logger.class);
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getServicesManager()).thenReturn(services);
        when(plugins.getPlugin("ServerFeatures")).thenReturn(features);
        when(features.isEnabled()).thenReturn(true);

        var firstProvider =
                new RegisteredServiceProvider<MockWorldManagerService>(
                        MockWorldManagerService.class,
                        firstGeneration,
                        ServicePriority.Normal,
                        features);
        when(services.getRegistration(MockWorldManagerService.class)).thenReturn(firstProvider);

        try (var registry =
                new ExternalWorldRegistry(
                        server, logger, MockWorldManagerService.class.getName())) {
            AutoCloseable lease = registry.claim("Crypt_0");
            assertEquals(Map.of("minecraft:crypt_0", "Dungeons"), firstGeneration.activeClaims);

            // Simulate /serverfeatures reload WorldManager: unregister old, register new.
            var unregisterEvent = mock(ServiceUnregisterEvent.class);
            doReturn(firstProvider).when(unregisterEvent).getProvider();
            registry.onServiceUnregister(unregisterEvent);
            var secondProvider =
                    new RegisteredServiceProvider<MockWorldManagerService>(
                            MockWorldManagerService.class,
                            secondGeneration,
                            ServicePriority.Normal,
                            features);
            when(services.getRegistration(MockWorldManagerService.class))
                    .thenReturn(secondProvider);
            var registerEvent = mock(ServiceRegisterEvent.class);
            doReturn(secondProvider).when(registerEvent).getProvider();
            registry.onServiceRegister(registerEvent);

            assertEquals(Map.of("minecraft:crypt_0", "Dungeons"), secondGeneration.activeClaims);

            lease.close();
            lease.close();
            assertTrue(secondGeneration.activeClaims.isEmpty());
            assertEquals(1, secondGeneration.closes.get());
        }
    }

    @Test
    void claimIfUnmanagedSkipsManagedAndDefaultWorldsButClaimsUnmanagedOnes() throws Exception {
        var manager = new RecordingWorldManager(Set.of("minecraft:managed_map"));
        var server = mock(ServerStub.class);
        var plugins = mock(PluginManager.class);
        var services = mock(ServicesManager.class);
        var features = mock(Plugin.class);
        var logger = mock(Logger.class);
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getServicesManager()).thenReturn(services);
        when(plugins.getPlugin("ServerFeatures")).thenReturn(features);
        when(features.isEnabled()).thenReturn(true);
        var provider =
                new RegisteredServiceProvider<MockWorldManagerService>(
                        MockWorldManagerService.class, manager, ServicePriority.Normal, features);
        when(services.getRegistration(MockWorldManagerService.class)).thenReturn(provider);

        try (var registry =
                new ExternalWorldRegistry(
                        server, logger, MockWorldManagerService.class.getName())) {
            registry.claimIfUnmanaged("minecraft:overworld").close();
            registry.claimIfUnmanaged("minecraft:managed_map").close();
            assertTrue(manager.activeClaims.isEmpty());
            assertEquals(0, manager.registrations.get());

            AutoCloseable unmanaged = registry.claimIfUnmanaged("minecraft:custom_import");
            assertEquals(Map.of("minecraft:custom_import", "Dungeons"), manager.activeClaims);
            unmanaged.close();
            assertTrue(manager.activeClaims.isEmpty());
        }
    }

    @Test
    void incompatibleServerFeaturesWarnsOnceAndDegradesGracefully() throws Exception {
        var server = mock(ServerStub.class);
        var plugins = mock(PluginManager.class);
        var services = mock(ServicesManager.class);
        var features = mock(Plugin.class);
        var logger = mock(Logger.class);
        when(server.getPluginManager()).thenReturn(plugins);
        when(server.getServicesManager()).thenReturn(services);
        when(plugins.getPlugin("ServerFeatures")).thenReturn(features);
        when(features.isEnabled()).thenReturn(true);
        LegacyWorldManagerService legacy = reference -> Optional.empty();
        var provider =
                new RegisteredServiceProvider<LegacyWorldManagerService>(
                        LegacyWorldManagerService.class, legacy, ServicePriority.Normal, features);
        when(services.getRegistration(LegacyWorldManagerService.class)).thenReturn(provider);

        try (var registry =
                new ExternalWorldRegistry(
                        server, logger, LegacyWorldManagerService.class.getName())) {
            registry.claim("minecraft:crypt_0").close();
            registry.claim("minecraft:crypt_1").close();
        }

        verify(logger, times(1)).warn(anyString());
    }

    @Test
    void dungeonInstanceClaimsBeforeCreateRetainsAcrossUnloadFailureAndReleasesOnDisposal()
            throws Exception {
        var rules = new YamlConfiguration();
        rules.set("rules.world.freeze_random_ticks", false);
        try (var f = new RunFixture(directory, rules)) {
            var manager = new RecordingWorldManager(Set.of());
            var server = Bukkit.getServer();
            var plugins = mock(PluginManager.class);
            var services = mock(ServicesManager.class);
            var features = mock(Plugin.class);
            when(server.getPluginManager()).thenReturn(plugins);
            when(server.getServicesManager()).thenReturn(services);
            when(plugins.getPlugin("ServerFeatures")).thenReturn(features);
            when(features.isEnabled()).thenReturn(true);
            var provider =
                    new RegisteredServiceProvider<MockWorldManagerService>(
                            MockWorldManagerService.class,
                            manager,
                            ServicePriority.Normal,
                            features);
            when(services.getRegistration(MockWorldManagerService.class)).thenReturn(provider);

            var registry =
                    new ExternalWorldRegistry(
                            server,
                            f.paper.plugin.getSLF4JLogger(),
                            MockWorldManagerService.class.getName());
            f.paper.runtime.setExternalWorlds(registry);

            var claimedDuringCreate = new AtomicBoolean(false);
            var instance = new TestWorldInstance(f.dungeon, new CountDownLatch(1), "crypt_0");
            var world = mock(World.class);
            when(world.getName()).thenReturn("crypt_0");
            when(world.getWorldFolder()).thenReturn(directory.resolve("crypt_0").toFile());
            when(world.getSpawnLocation()).thenReturn(new org.bukkit.Location(world, 0, 64, 0));
            when(world.getPlayerCount()).thenReturn(0);
            when(world.getEntitiesByClass(org.bukkit.entity.TextDisplay.class))
                    .thenReturn(java.util.List.of());
            var creator = mock(WorldCreator.class);
            when(creator.key()).thenReturn(org.bukkit.NamespacedKey.minecraft("crypt_0"));
            when(creator.createWorld())
                    .thenAnswer(
                            ignored -> {
                                claimedDuringCreate.set(
                                        manager.activeClaims.containsKey("minecraft:crypt_0"));
                                return world;
                            });

            instance.startWith(creator);
            assertTrue(claimedDuringCreate.get(), "World must be claimed before createWorld()");
            assertEquals(Map.of("minecraft:crypt_0", "Dungeons"), manager.activeClaims);

            // Failed unload must retain the external claim while the world stays loaded.
            f.paper.bukkit.when(() -> Bukkit.unloadWorld(world, false)).thenReturn(false);
            assertFalse(instance.disposeAsync().join());
            assertEquals(Map.of("minecraft:crypt_0", "Dungeons"), manager.activeClaims);

            // Successful retry releases the claim once the world is unloaded.
            f.paper.bukkit.when(() -> Bukkit.unloadWorld(world, false)).thenReturn(true);
            assertTrue(instance.disposeAsync().join());
            assertTrue(manager.activeClaims.isEmpty());
            registry.close();
        }
    }

    private interface ServerStub extends org.bukkit.Server {}

    private static final class TestWorldInstance extends DungeonInstance {
        TestWorldInstance(
                nl.hauntedmc.dungeons.model.dungeon.DungeonDefinition dungeon,
                CountDownLatch latch,
                String worldName) {
            super(dungeon, latch);
            this.instanceWorldName = worldName;
        }

        void startWith(WorldCreator creator) {
            this.initializeWorld(creator);
        }

        @Override
        public void onDispose() {}
    }
}
