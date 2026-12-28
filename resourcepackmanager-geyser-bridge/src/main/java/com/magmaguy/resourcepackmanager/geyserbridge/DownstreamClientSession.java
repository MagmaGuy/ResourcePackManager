package com.magmaguy.resourcepackmanager.geyserbridge;

import org.geysermc.mcprotocollib.network.Session;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Reads the Java connection from Geyser's {@code DownstreamSession}.
 * Geyser 2.11's {@code getSession()} returns {@code ClientSession}; later
 * builds return {@code ClientNetworkSession}. A compiled call is bound to one
 * of those descriptors, so this looks the method up on the live class.
 */
final class DownstreamClientSession {

    private static final ClassValue<Method> GET_SESSION = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> type) {
            try {
                return type.getMethod("getSession");
            } catch (NoSuchMethodException missing) {
                return null;
            }
        }
    };

    private DownstreamClientSession() {
    }

    static Session of(Object downstream) {
        if (downstream == null) {
            return null;
        }
        Method method = GET_SESSION.get(downstream.getClass());
        if (method == null) {
            return null;
        }
        try {
            Object session = method.invoke(downstream);
            return session instanceof Session clientSession ? clientSession : null;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Failed to read Geyser's downstream Java session", cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to read Geyser's downstream Java session", e);
        }
    }
}
