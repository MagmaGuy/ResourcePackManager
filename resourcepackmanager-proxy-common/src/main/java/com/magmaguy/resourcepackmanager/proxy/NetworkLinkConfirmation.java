package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.gameport.LinkCheck;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Shows servers that got this proxy's network key without a signature that it is the proxy's, on their Minecraft
 * port. The proxy reaches that port in every network, because players do.
 *
 * <p>A server without the plugin only sees a connection that ends early, so few are made: after a player brought the
 * key, a few tries, and then none for a while.</p>
 */
final class NetworkLinkConfirmation {
    private static final Duration[] WAITS = {Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofMinutes(2)};
    private static final Duration PAUSE = Duration.ofMinutes(10);
    private static final int TIMEOUT_MILLIS = 5_000;

    @FunctionalInterface
    interface Question {
        LinkCheck.Result ask(String host, int port, InetAddress from, String networkKey, int timeoutMillis);
    }

    private record Try(InetAddress from, int number, Instant next) {
    }

    private final ProxyLogger logger;
    private final String networkKey;
    private final Question question;
    private final Map<String, Try> tries = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();

    NetworkLinkConfirmation(ProxyLogger logger, String networkKey, Question question) {
        this.logger = logger;
        this.networkKey = networkKey;
        this.question = question;
    }

    /**
     * A player's connection has just carried the unsigned key to a server.
     *
     * @param from the address that connection was made from, or null for the system's choice. The server only listens
     *             to a proof from there
     */
    void keySent(String backend, InetAddress from) {
        Instant now = Instant.now();
        tries.compute(backend, (name, last) -> last != null && (last.number() < WAITS.length || now.isBefore(last.next()))
                ? last : new Try(from, 0, now.plus(WAITS[0])));
    }

    /**
     * Asks the next server that is due, without waiting for its answer.
     *
     * @param ready   whether it is known by now if the server's pack port answers
     * @param settled whether the server has seen the key on its pack port already
     * @param linked  whether magmaguy.com lists the server under this key. That stays for a while after a server lost
     *                its key, so it still gets one try
     */
    void poll(List<BackendListProvider.Backend> backends, Predicate<String> ready, Predicate<String> settled,
              Predicate<BackendListProvider.Backend> linked, Instant now) {
        if (networkKey == null || networkKey.isBlank()) return;
        for (BackendListProvider.Backend backend : backends) {
            Try due = tries.get(backend.name());
            if (due == null || due.number() >= WAITS.length || now.isBefore(due.next()) || !ready.test(backend.name())) continue;
            if (settled.test(backend.name()) || due.number() > 0 && linked.test(backend)) {
                tries.put(backend.name(), new Try(due.from(), WAITS.length, now.plus(PAUSE)));
                continue;
            }
            if (!running.compareAndSet(false, true)) return;
            Thread thread = new Thread(() -> {
                try {
                    ask(backend, due);
                } finally {
                    running.set(false);
                }
            }, "RSPM-LinkCheck");
            thread.setDaemon(true);
            thread.start();
            return;
        }
    }

    private void ask(BackendListProvider.Backend backend, Try due) {
        LinkCheck.Result result = question.ask(backend.host(), backend.mcPort(), due.from(), networkKey, TIMEOUT_MILLIS);
        int number = result == LinkCheck.Result.SAME_KEY ? WAITS.length : due.number() + 1;
        tries.put(backend.name(), new Try(due.from(), number,
                Instant.now().plus(number < WAITS.length ? WAITS[number] : PAUSE)));
        if (result == LinkCheck.Result.SAME_KEY)
            logger.info("[RSPM] Confirmed the network key with backend '" + backend.name() + "' on its Minecraft port.");
        else if (result == LinkCheck.Result.OTHER_KEY && number == WAITS.length)
            logger.warn("[RSPM] Backend '" + backend.name() + "' holds another network key than this proxy. Compare the"
                    + " fingerprints of /rspm status on both.");
    }
}
