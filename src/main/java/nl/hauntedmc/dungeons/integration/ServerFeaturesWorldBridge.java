package nl.hauntedmc.dungeons.integration;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.function.Consumer;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

/**
 * Optional cross-classloader bridge to ServerFeatures' WorldManagerService capability.
 *
 * <p>Resolves the service interface from the enabled ServerFeatures plugin classloader so Dungeons
 * retains zero hard dependency on ServerFeatures and degrades gracefully when ServerFeatures is
 * absent, WorldManager is disabled, or an older ServerFeatures build predates external-world
 * delegation.
 */
final class ServerFeaturesWorldBridge {
    static final String SERVICE_TYPE_NAME =
            "nl.hauntedmc.serverfeatures.api.capability.world.WorldManagerService";

    private final Object provider;
    private final Method findMethod;
    private final Method registerMethod;

    private ServerFeaturesWorldBridge(Object provider, Method findMethod, Method registerMethod) {
        this.provider = provider;
        this.findMethod = findMethod;
        this.registerMethod = registerMethod;
    }

    @Nullable
    static ServerFeaturesWorldBridge discover(
            @Nullable Server server,
            String serviceTypeName,
            @Nullable ServerFeaturesWorldBridge previous,
            Consumer<String> onIncompatible) {
        if (server == null) return null;
        Plugin features = server.getPluginManager().getPlugin("ServerFeatures");
        if (features == null || !features.isEnabled()) return null;
        Class<?> serviceType;
        try {
            serviceType =
                    Class.forName(serviceTypeName, false, features.getClass().getClassLoader());
        } catch (ClassNotFoundException absent) {
            return null;
        }
        var registration = server.getServicesManager().getRegistration(serviceType);
        if (registration == null) return null;
        Object provider = registration.getProvider();
        if (provider == null) return null;
        if (previous != null && previous.provider == provider) return previous;
        return bind(serviceType, provider, onIncompatible);
    }

    @Nullable
    static ServerFeaturesWorldBridge bind(
            Class<?> serviceType, Object provider, Consumer<String> onIncompatible) {
        if (serviceType == null || provider == null) return null;
        try {
            Method find = serviceType.getMethod("find", String.class);
            Method register =
                    serviceType.getMethod("registerExternalWorld", String.class, String.class);
            return new ServerFeaturesWorldBridge(provider, find, register);
        } catch (NoSuchMethodException | LinkageError incompatible) {
            onIncompatible.accept(
                    "Installed ServerFeatures WorldManager does not support external-world"
                            + " delegation; update ServerFeatures so WorldManager does not block"
                            + " dungeon worlds.");
            return null;
        }
    }

    Object provider() {
        return this.provider;
    }

    boolean isManagedWorld(String worldKey) {
        Object result = invoke(this.findMethod, this.provider, worldKey);
        return result instanceof Optional<?> optional && optional.isPresent();
    }

    AutoCloseable registerExternalWorld(String worldKey, String owner) {
        Object handle = invoke(this.registerMethod, this.provider, worldKey, owner);
        if (handle instanceof AutoCloseable closeable) {
            return closeable;
        }
        throw new IllegalStateException(
                "WorldManagerService.registerExternalWorld did not return an AutoCloseable handle");
    }

    private static Object invoke(Method method, Object target, Object... args) {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(
                    "ServerFeatures WorldManager bridge invocation failed", failure.getCause());
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException(
                    "ServerFeatures WorldManager bridge invocation failed", failure);
        }
    }
}
