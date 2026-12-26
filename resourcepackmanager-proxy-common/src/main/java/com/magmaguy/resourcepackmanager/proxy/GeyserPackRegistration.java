package com.magmaguy.resourcepackmanager.proxy;

import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Registers a pack on {@link SessionLoadResourcePacksEvent} against whichever
 * Geyser is running. Geyser 2.13 removed {@code register(ResourcePack)}; 2.12
 * still has it. A direct call compiled against only one of those APIs fails on
 * the other, so this probes the live event class.
 */
public final class GeyserPackRegistration {

    private static final ResourcePackOption<?>[] NO_OPTIONS = new ResourcePackOption<?>[0];

    private GeyserPackRegistration() {
    }

    /**
     * @return {@code false} only when the legacy boolean method is used and
     *         Geyser refuses the pack. The 2.6.2+ method returns void and
     *         throws on failure.
     */
    public static boolean register(SessionLoadResourcePacksEvent event, ResourcePack pack) {
        return register((Object) event, pack);
    }

    static boolean register(Object event, ResourcePack pack) {
        Method withOptions = method(event.getClass(), ResourcePack.class, ResourcePackOption[].class);
        if (withOptions != null) {
            invoke(withOptions, event, pack, NO_OPTIONS);
            return true;
        }
        Method legacy = method(event.getClass(), ResourcePack.class);
        if (legacy != null) {
            Object result = invoke(legacy, event, pack);
            return !Boolean.FALSE.equals(result);
        }
        throw new IllegalStateException("Geyser SessionLoadResourcePacksEvent has no register method");
    }

    private static Method method(Class<?> type, Class<?>... parameters) {
        try {
            return type.getMethod("register", parameters);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Object invoke(Method method, Object event, Object... args) {
        try {
            return method.invoke(event, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException(cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to register a Geyser resource pack", e);
        }
    }
}
