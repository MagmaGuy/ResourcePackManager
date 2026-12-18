package com.magmaguy.resourcepackmanager.bungee;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.Test;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Reading BungeeCord's listener set, a plain {@link HashSet} its bind callback adds to and
 * {@code stopListeners} clears on other threads, while pack hosting attaches every few milliseconds.
 */
class ListenerSetReadTest {

    @Test
    void onlyListeningChannelsAreTaken() {
        NioServerSocketChannel listening = new NioServerSocketChannel();
        EmbeddedChannel query = new EmbeddedChannel();
        try {
            List<Channel> found = BungeeJavaDeliveryListener.serverChannelsIn(List.of(listening, query, "other"));
            assertEquals(List.of(listening), found);
        } finally {
            // Never registered to an event loop, so its socket is closed directly.
            listening.unsafe().closeForcibly();
            query.close();
        }
    }

    @Test
    void aReadThatOverlapsAChangeIsMarkedAsOneToRetry() {
        // What JDK 16 and later throw from HashSet.toArray when an element is added mid-copy.
        Collection<Object> changing = new AbstractCollection<>() {
            @Override
            public Iterator<Object> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public Object[] toArray() {
                throw new ArrayIndexOutOfBoundsException("Index 0 out of bounds for length 0");
            }
        };
        assertThrows(BungeeJavaDeliveryListener.ListenersChanging.class,
                () -> BungeeJavaDeliveryListener.serverChannelsIn(changing));
    }

    /**
     * Not every run lands a read inside a change; the test asserts only that none fails any other way,
     * so it cannot be flaky. With the wrapping removed it reproduced the failure within a fraction of
     * a second.
     */
    @Test
    void aSetChangedFromAnotherThreadNeverFailsTheReadAnyOtherWay() throws Exception {
        Set<Object> listeners = new HashSet<>();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread proxy = new Thread(() -> {
            // greload: stopListeners clears the set, the bind callback adds the new listener.
            while (running.get()) {
                listeners.clear();
                listeners.add(new Object());
                listeners.add(new Object());
            }
        }, "proxy-binds");
        proxy.setDaemon(true);
        AtomicReference<Throwable> other = new AtomicReference<>();
        proxy.start();
        try {
            long until = System.nanoTime() + 500_000_000L;
            while (System.nanoTime() < until && other.get() == null) {
                try {
                    BungeeJavaDeliveryListener.serverChannelsIn(listeners);
                } catch (BungeeJavaDeliveryListener.ListenersChanging expected) {
                    // Retried on the next attempt.
                } catch (Throwable unexpected) {
                    other.set(unexpected);
                }
            }
        } finally {
            running.set(false);
            proxy.join(2000);
        }
        assertNull(other.get(), "a read overlapping a change must only ever ask for a retry");
    }
}
