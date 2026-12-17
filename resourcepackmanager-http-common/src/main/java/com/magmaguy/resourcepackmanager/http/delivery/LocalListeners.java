package com.magmaguy.resourcepackmanager.http.delivery;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collection;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The addresses this process itself accepts Minecraft connections on.
 *
 * <p>Built from the sockets the platform actually bound, never from
 * configuration or from anything a client sent. A listener bound to one address
 * owns that address only; a listener bound to the wildcard address owns every
 * address of this machine's own network interfaces, on that port.</p>
 */
public final class LocalListeners {

    private static final long INTERFACE_CACHE_MILLIS = 30_000L;

    private final Supplier<? extends Collection<InetSocketAddress>> bound;
    private final Supplier<Set<InetAddress>> interfaces;
    private Set<InetAddress> cachedInterfaces = Set.of();
    private long cachedAtMillis;

    /** @param bound the sockets the platform listens on for players, read on every use */
    public LocalListeners(Supplier<? extends Collection<InetSocketAddress>> bound) {
        this(bound, LocalListeners::machineAddresses);
    }

    LocalListeners(Supplier<? extends Collection<InetSocketAddress>> bound, Supplier<Set<InetAddress>> interfaces) {
        this.bound = bound;
        this.interfaces = interfaces;
    }

    /** Whether a connection to this address and port can only arrive at one of our own listeners. */
    public boolean owns(InetAddress address, int port) {
        if (address == null || address.isAnyLocalAddress() || address.isMulticastAddress()) return false;
        Collection<InetSocketAddress> sockets;
        try {
            sockets = bound.get();
        } catch (RuntimeException unreadable) {
            return false;
        }
        if (sockets == null) return false;
        for (InetSocketAddress socket : sockets) {
            if (socket == null || socket.getPort() != port || socket.getAddress() == null) continue;
            InetAddress local = socket.getAddress();
            if (local.isAnyLocalAddress()) {
                if (ownInterfaceAddresses().contains(address)) return true;
            } else if (local.equals(address)) {
                return true;
            }
        }
        return false;
    }

    /** The ports currently bound, for diagnostics. */
    public Set<Integer> ports() {
        Set<Integer> ports = new HashSet<>();
        try {
            Collection<InetSocketAddress> sockets = bound.get();
            if (sockets != null) for (InetSocketAddress socket : sockets) if (socket != null) ports.add(socket.getPort());
        } catch (RuntimeException unreadable) {
            // Reported as no listeners.
        }
        return ports;
    }

    private synchronized Set<InetAddress> ownInterfaceAddresses() {
        long now = System.currentTimeMillis();
        if (cachedAtMillis == 0L || now - cachedAtMillis > INTERFACE_CACHE_MILLIS) {
            try {
                cachedInterfaces = interfaces.get();
            } catch (RuntimeException unreadable) {
                cachedInterfaces = Set.of();
            }
            cachedAtMillis = now;
        }
        return cachedInterfaces;
    }

    /** Every address assigned to an interface of this machine that is up. */
    static Set<InetAddress> machineAddresses() {
        Set<InetAddress> addresses = new HashSet<>();
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface network = all.nextElement();
                try {
                    if (!network.isUp()) continue;
                } catch (SocketException unknownState) {
                    continue;
                }
                Enumeration<InetAddress> assigned = network.getInetAddresses();
                while (assigned.hasMoreElements()) {
                    InetAddress address = assigned.nextElement();
                    try {
                        // Drop the interface scope so a literal a client sent compares equal.
                        addresses.add(InetAddress.getByAddress(address.getAddress()));
                    } catch (java.net.UnknownHostException impossible) {
                        // getAddress() always has a valid length.
                    }
                }
            }
        } catch (SocketException unreadable) {
            // No interfaces readable: nothing is owned through a wildcard bind.
        }
        return addresses;
    }

    /** A fixed set of sockets, for platforms that report one bound address. */
    public static LocalListeners of(Supplier<InetSocketAddress> single) {
        return new LocalListeners(() -> {
            InetSocketAddress socket = single.get();
            return socket == null ? List.of() : List.of(socket);
        });
    }
}
