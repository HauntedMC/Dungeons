package nl.hauntedmc.dungeons.integration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.bukkit.Server;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Tracks active dungeon-owned worlds and optionally delegates their ownership to ServerFeatures'
 * WorldManager capability.
 *
 * <p>When ServerFeatures is absent or WorldManager is disabled, claims remain lightweight local
 * records with zero side effects. When WorldManager starts or reloads, every active claim is
 * synchronously synchronized onto the new service generation via {@link ServiceRegisterEvent} so
 * live runs and editor sessions are never interrupted.
 */
public final class ExternalWorldRegistry implements Listener, AutoCloseable {
    static final String OWNER = "Dungeons";
    private static final Set<String> DEFAULT_WORLDS =
            Set.of("minecraft:overworld", "minecraft:the_nether", "minecraft:the_end");
    private static final AutoCloseable NOOP = () -> {};

    private final Server server;
    private final Logger logger;
    private final String serviceTypeName;
    private final Map<String, KeySlot> slots = new LinkedHashMap<>();
    @Nullable private ServerFeaturesWorldBridge bridge;
    private boolean incompatibilityWarned;
    private boolean closed;

    public ExternalWorldRegistry(Plugin plugin) {
        this(
                Objects.requireNonNull(plugin, "plugin").getServer(),
                plugin.getSLF4JLogger(),
                ServerFeaturesWorldBridge.SERVICE_TYPE_NAME);
    }

    ExternalWorldRegistry(Server server, Logger logger, String serviceTypeName) {
        this.server = Objects.requireNonNull(server, "server");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.serviceTypeName = Objects.requireNonNull(serviceTypeName, "serviceTypeName");
    }

    /**
     * Claims a dungeon-owned world key (such as an instance or temporary creation world) before
     * Paper loads it. Close the returned handle after the world has been unloaded.
     */
    public AutoCloseable claim(@Nullable String worldKey) {
        return this.claimInternal(worldKey, false);
    }

    /**
     * Claims a world key only when it is not a vanilla default dimension or already managed by
     * WorldManager. Used for short-lived template imports where the source world may already belong
     * to WorldManager's catalog.
     */
    public AutoCloseable claimIfUnmanaged(@Nullable String worldKey) {
        return this.claimInternal(worldKey, true);
    }

    @EventHandler
    public void onServiceRegister(ServiceRegisterEvent event) {
        if (this.closed || event == null || event.getProvider() == null) return;
        Class<?> serviceType = event.getProvider().getService();
        if (serviceType == null || !this.serviceTypeName.equals(serviceType.getName())) {
            return;
        }
        Object provider = event.getProvider().getProvider();
        if (provider == null) return;
        if (this.bridge != null && this.bridge.provider() == provider) return;
        this.detachRemoteHandles();
        this.bridge = ServerFeaturesWorldBridge.bind(serviceType, provider, this::warnIncompatible);
        if (this.bridge != null) {
            this.syncActiveClaims(this.bridge);
        }
    }

    @EventHandler
    public void onServiceUnregister(ServiceUnregisterEvent event) {
        if (event == null || event.getProvider() == null) return;
        Class<?> serviceType = event.getProvider().getService();
        if (serviceType == null || !this.serviceTypeName.equals(serviceType.getName())) {
            return;
        }
        if (this.bridge != null && this.bridge.provider() == event.getProvider().getProvider()) {
            this.bridge = null;
            for (KeySlot slot : this.slots.values()) {
                slot.remoteHandle = null;
            }
        }
    }

    @Override
    public void close() {
        if (this.closed) return;
        this.closed = true;
        this.detachRemoteHandles();
        this.slots.clear();
        this.bridge = null;
    }

    private AutoCloseable claimInternal(@Nullable String rawKey, boolean skipManaged) {
        String key = normalizeKey(rawKey);
        if (this.closed || key == null) return NOOP;
        if (skipManaged && DEFAULT_WORLDS.contains(key)) return NOOP;

        ServerFeaturesWorldBridge current = this.resolveBridge();
        if (skipManaged && current != null && current.isManagedWorld(key)) {
            return NOOP;
        }

        KeySlot slot = this.slots.get(key);
        boolean created = false;
        if (slot == null) {
            slot = new KeySlot(key, skipManaged);
            if (current != null) {
                try {
                    slot.remoteHandle = current.registerExternalWorld(key, OWNER);
                } catch (IllegalArgumentException conflict) {
                    if (skipManaged) return NOOP;
                    this.logger.error(
                            "WorldManager refused external ownership claim for dungeon world '{}'.",
                            key,
                            conflict);
                    throw conflict;
                }
            }
            this.slots.put(key, slot);
            created = true;
        } else if (!skipManaged) {
            slot.skipManaged = false;
        }

        LeaseHandle lease = new LeaseHandle(slot);
        slot.leases.add(lease);
        if (!created && current != null && slot.remoteHandle == null) {
            this.attachSlot(current, slot);
        }
        return lease;
    }

    @Nullable
    private ServerFeaturesWorldBridge resolveBridge() {
        ServerFeaturesWorldBridge discovered =
                ServerFeaturesWorldBridge.discover(
                        this.server, this.serviceTypeName, this.bridge, this::warnIncompatible);
        if (discovered != this.bridge) {
            if (this.bridge != null) {
                this.detachRemoteHandles();
            }
            this.bridge = discovered;
            if (discovered != null && !this.slots.isEmpty()) {
                this.syncActiveClaims(discovered);
            }
        }
        return this.bridge;
    }

    private void syncActiveClaims(ServerFeaturesWorldBridge target) {
        for (KeySlot slot : new ArrayList<>(this.slots.values())) {
            this.attachSlot(target, slot);
        }
    }

    private void attachSlot(ServerFeaturesWorldBridge target, KeySlot slot) {
        if (slot.remoteHandle != null) return;
        if (slot.skipManaged
                && (DEFAULT_WORLDS.contains(slot.key) || target.isManagedWorld(slot.key))) {
            return;
        }
        try {
            slot.remoteHandle = target.registerExternalWorld(slot.key, OWNER);
        } catch (RuntimeException failure) {
            this.logger.warn(
                    "Could not register active dungeon world '{}' with ServerFeatures"
                            + " WorldManager.",
                    slot.key,
                    failure);
        }
    }

    private void releaseLease(LeaseHandle lease) {
        KeySlot slot = lease.slot;
        if (!slot.leases.remove(lease)) return;
        if (!slot.leases.isEmpty()) return;
        this.slots.remove(slot.key, slot);
        this.closeRemoteHandle(slot);
    }

    private void detachRemoteHandles() {
        for (KeySlot slot : this.slots.values()) {
            this.closeRemoteHandle(slot);
        }
    }

    private void closeRemoteHandle(KeySlot slot) {
        AutoCloseable handle = slot.remoteHandle;
        slot.remoteHandle = null;
        if (handle == null) return;
        try {
            handle.close();
        } catch (Exception failure) {
            this.logger.warn(
                    "Failed to release WorldManager external claim for '{}'.", slot.key, failure);
        }
    }

    private void warnIncompatible(String message) {
        if (this.incompatibilityWarned) return;
        this.incompatibilityWarned = true;
        this.logger.warn(message);
    }

    @Nullable
    static String normalizeKey(@Nullable String rawKey) {
        if (rawKey == null || rawKey.isBlank()) return null;
        String trimmed = rawKey.strip().toLowerCase(Locale.ROOT);
        return trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
    }

    private static final class KeySlot {
        private final String key;
        private boolean skipManaged;
        private final Set<LeaseHandle> leases = new LinkedHashSet<>();
        @Nullable private AutoCloseable remoteHandle;

        private KeySlot(String key, boolean skipManaged) {
            this.key = key;
            this.skipManaged = skipManaged;
        }
    }

    private final class LeaseHandle implements AutoCloseable {
        private final KeySlot slot;
        private boolean released;

        private LeaseHandle(KeySlot slot) {
            this.slot = slot;
        }

        @Override
        public void close() {
            if (this.released) return;
            this.released = true;
            ExternalWorldRegistry.this.releaseLease(this);
        }
    }
}
