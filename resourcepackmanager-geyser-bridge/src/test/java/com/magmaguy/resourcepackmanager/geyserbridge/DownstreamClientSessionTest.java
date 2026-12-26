package com.magmaguy.resourcepackmanager.geyserbridge;

import org.geysermc.mcprotocollib.network.ClientSession;
import org.geysermc.mcprotocollib.network.Session;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class DownstreamClientSessionTest {

    @Test
    void readsClientSessionReturnType() {
        ClientSession session = proxy(ClientSession.class);
        assertSame(session, DownstreamClientSession.of(new ClientSessionDownstream(session)));
    }

    @Test
    void readsChangedReturnType() {
        NetworkSession session = proxy(NetworkSession.class);
        assertSame(session, DownstreamClientSession.of(new NetworkSessionDownstream(session)));
    }

    @Test
    void returnsNullWhenDownstreamOrSessionIsMissing() {
        assertNull(DownstreamClientSession.of(null));
        assertNull(DownstreamClientSession.of(new ClientSessionDownstream(null)));
        assertNull(DownstreamClientSession.of(new Object()));
        assertNull(DownstreamClientSession.of(new UnrelatedSessionDownstream()));
    }

    private static <T extends Session> T proxy(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> {
                    Class<?> returns = method.getReturnType();
                    if (returns == boolean.class) return false;
                    if (returns == int.class) return 0;
                    if (returns == long.class) return 0L;
                    return null;
                }));
    }

    public static final class ClientSessionDownstream {
        private final ClientSession session;

        ClientSessionDownstream(ClientSession session) {
            this.session = session;
        }

        public ClientSession getSession() {
            return session;
        }
    }

    public interface NetworkSession extends Session {
    }

    public static final class NetworkSessionDownstream {
        private final NetworkSession session;

        NetworkSessionDownstream(NetworkSession session) {
            this.session = session;
        }

        public NetworkSession getSession() {
            return session;
        }
    }

    public static final class UnrelatedSessionDownstream {
        public String getSession() {
            return "not-a-session";
        }
    }
}
