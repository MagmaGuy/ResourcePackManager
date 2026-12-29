package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Addresses claimed by clients. The one real socket is a same-port listener on loopback that
 * the test itself owns; every other destination exists only as an entry in a recording
 * transport, so a claim that must not be contacted is shown never to have been.
 */
class PlayerHostRoutesTest {

    private final RouteVerifier verifier = new RouteVerifier();
    /** Every destination anything tried to connect to. */
    private final List<InetSocketAddress> connections = new CopyOnWriteArrayList<>();
    /** Every name anything tried to look up. */
    private final List<String> lookups = new CopyOnWriteArrayList<>();
    /** Every URL handed to the outside checker. */
    private final List<String> outsideUrls = new CopyOnWriteArrayList<>();
    private EventLoopGroup group;
    private Channel listener;
    private GamePortPackService service;
    private int port;

    /** Records the attempt, then really connects only when the destination is the test's own listener. */
    private final PinnedTransport recording = (destination, path, timeout) -> {
        connections.add(destination);
        if (destination.getAddress().isLoopbackAddress() && destination.getPort() == port) {
            PinnedTransport.SOCKET.get(destination, path, timeout);
        } else {
            throw new IOException("fake transport: not the test listener");
        }
    };

    @BeforeEach
    void start() throws Exception {
        service = new GamePortPackService(verifier::observe);
        group = new NioEventLoopGroup(1);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        port = ((InetSocketAddress) listener.localAddress()).getPort();
        ServerChannelInjector.inject(listener, service);
    }

    @AfterEach
    void stop() throws Exception {
        service.close();
        listener.close().sync();
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    private static InetAddress ip(String literal) {
        return NetAddresses.literal(literal);
    }

    /** Listeners as the platform would report them, on a machine with the given interface addresses. */
    private LocalListeners listeners(String boundHost, Set<InetAddress> machine) {
        InetSocketAddress bound = new InetSocketAddress(ip(boundHost), port);
        return new LocalListeners(() -> List.of(bound), () -> machine);
    }

    private PlayerHostRoutes routes(LocalListeners listeners, Collection<String> trusted,
                                    RouteVerifier.OutsideProbe outside, PlayerHostRoutes.LocalNameResolver resolver) {
        RouteVerifier.OutsideProbe recordingOutside = outside == null ? null : url -> {
            outsideUrls.add(url);
            return outside.probe(url);
        };
        return new PlayerHostRoutes(verifier, Runnable::run, recordingOutside, listeners, () -> trusted, recording,
                name -> {
                    lookups.add(name);
                    if (resolver == null) throw new UnknownHostException(name);
                    return resolver.resolve(name);
                });
    }

    private PlayerHostRoutes loopbackRoutes() {
        return routes(listeners("127.0.0.1", Set.of()), List.of(), null, null);
    }

    private static final RouteVerifier.OutsideProbe NEVER_ARRIVES = url -> new ProbeResult(false, 0, 0, "CONNECT_TIMEOUT");

    @Test
    void ourOwnListenerAddressIsUsedOnceARequestToItArrivedHere() {
        PlayerHostRoutes routes = loopbackRoutes();
        HostPort ours = HostPort.parse("127.0.0.1", port);
        assertNull(routes.trustedBase(ours), "a claim alone is never put in a URL");
        routes.prepare(ours);
        assertEquals("http://127.0.0.1:" + port, routes.trustedBase(ours));
        assertEquals(List.of(new InetSocketAddress(ip("127.0.0.1"), port)), connections,
                "the one request went to the bound listener address itself");
        assertTrue(lookups.isEmpty());
    }

    @Test
    void aWildcardListenerOwnsTheMachinesAddressesAndNoOthers() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"), ip("192.168.1.20"))),
                List.of(), NEVER_ARRIVES, null);
        // A LAN player who typed the server's LAN address: checked against that literal only.
        HostPort lan = HostPort.parse("192.168.1.20", port);
        assertEquals(PlayerHostRoutes.Step.LOCAL, routes.plan(lan).step());
        assertEquals(new InetSocketAddress(ip("192.168.1.20"), port), routes.plan(lan).ownListener());
        // The router, a neighbour and the cloud metadata address are not this machine.
        for (String other : new String[]{"192.168.1.1", "192.168.1.21", "10.0.0.5", "169.254.169.254", "172.17.0.1",
                "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1"}) {
            HostPort claim = HostPort.parse(other, port);
            assertEquals(PlayerHostRoutes.Step.REFUSE, routes.plan(claim).step(), other);
            routes.prepare(claim);
            assertNull(routes.trustedBase(claim), other);
        }
        assertTrue(connections.isEmpty(), "no private destination was contacted: " + connections);
        assertTrue(outsideUrls.isEmpty(), "no private address was handed to the outside checker: " + outsideUrls);
        assertTrue(lookups.isEmpty());
    }

    @Test
    void ourOwnAddressOnAnotherPortIsNotContacted() {
        // Something else on this machine (an admin panel, a database) at a port we do not serve.
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"), ip("192.168.1.20"))),
                List.of(), NEVER_ARRIVES, null);
        for (String host : new String[]{"127.0.0.1", "192.168.1.20", "localhost"}) {
            for (int other : new int[]{22, 80, 6379, 8080, port == 65535 ? port - 1 : port + 1}) {
                HostPort claim = HostPort.parse(host, other);
                routes.prepare(claim);
                assertNull(routes.trustedBase(claim), host + ":" + other);
            }
        }
        assertTrue(connections.isEmpty(), "nothing on this machine but the game port was contacted: " + connections);
        assertTrue(outsideUrls.isEmpty());
    }

    @Test
    void aListenerBoundToOneAddressDoesNotOwnTheOthers() {
        PlayerHostRoutes routes = routes(listeners("127.0.0.1", Set.of(ip("127.0.0.1"), ip("192.168.1.20"))),
                List.of(), NEVER_ARRIVES, null);
        HostPort lan = HostPort.parse("192.168.1.20", port);
        routes.prepare(lan);
        assertNull(routes.trustedBase(lan));
        assertTrue(connections.isEmpty());
    }

    @Test
    void aPublicNameIsNeverLookedUpOrContactedFromHere() {
        // The name could point anywhere, including inside this network; only the outside checker asks.
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"))), List.of(), NEVER_ARRIVES, null);
        HostPort claim = HostPort.parse("rebind.attacker.example.com", port);
        routes.prepare(claim);
        assertNull(routes.trustedBase(claim));
        assertTrue(connections.isEmpty(), "this server opened no connection: " + connections);
        assertTrue(lookups.isEmpty(), "this server looked nothing up: " + lookups);
        assertEquals(1, outsideUrls.size());
        assertTrue(outsideUrls.get(0).startsWith("http://rebind.attacker.example.com:" + port
                + GamePortPackService.VERIFY_PREFIX), outsideUrls.get(0));
    }

    @Test
    void aPublicNameIsUsedWhenTheOutsideRequestArrivesHere() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"))), List.of(), url -> {
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        }, null);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        routes.prepare(claim);
        assertEquals("http://play.example.com:25565", routes.trustedBase(claim));
        assertTrue(connections.isEmpty());
        assertTrue(lookups.isEmpty());
    }

    @Test
    void aConfirmedNameStaysUsedWhileTheOutsideCheckerIsDown() throws Exception {
        java.util.concurrent.atomic.AtomicReference<ProbeResult> answer = new java.util.concurrent.atomic.AtomicReference<>();
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(), url -> {
            if (answer.get() != null) return answer.get();
            if (outsideUrls.size() > 1) throw new IOException("magmaguy.com is down");
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        }, null);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        routes.prepare(claim);
        assertEquals("http://play.example.com:25565", routes.trustedBase(claim));

        // Checked again after a while, when nothing can be checked: that says nothing about the address.
        age(routes, PlayerHostRoutes.WINDOW_MILLIS + 1);
        routes.prepare(claim);
        assertEquals(2, outsideUrls.size());
        assertEquals("http://play.example.com:25565", routes.trustedBase(claim));
        // It is not tried again for every player who joins in the meantime.
        routes.prepare(claim);
        assertEquals(2, outsideUrls.size());

        // The confirmation still ends in time, however long the checker stays away.
        age(routes, PlayerHostRoutes.TRUST_MILLIS - PlayerHostRoutes.WINDOW_MILLIS - 5 * 60_000L);
        routes.prepare(claim);
        assertEquals(3, outsideUrls.size());
        assertEquals("http://play.example.com:25565", routes.trustedBase(claim));
        age(routes, 6 * 60_000L);
        assertNull(routes.trustedBase(claim));
        routes.prepare(claim);
        assertEquals(4, outsideUrls.size(), "and the address is checked again at once");
        assertNull(routes.trustedBase(claim));
    }

    @Test
    void ourOwnListenerIsNotKeptWhenItNoLongerAnswers() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean answers = new java.util.concurrent.atomic.AtomicBoolean(true);
        // A public address of this machine: asked from here first, and only then from outside.
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, Runnable::run, url -> {
            throw new IOException("magmaguy.com is down");
        }, listeners("203.0.114.7", Set.of()), List::of, (destination, path, timeout) -> {
            if (!answers.get()) throw new IOException("closed");
            assertTrue(verifier.observe(path.substring(path.lastIndexOf('-') + 1)));
        }, name -> { throw new UnknownHostException(name); });
        HostPort claim = HostPort.parse("203.0.114.7", port);
        routes.prepare(claim);
        assertEquals(claim.httpBase(), routes.trustedBase(claim));
        answers.set(false);
        age(routes, PlayerHostRoutes.WINDOW_MILLIS + 1);
        routes.prepare(claim);
        assertNull(routes.trustedBase(claim), "a check that ran and failed counts");
    }

    @Test
    void aConfirmedNameIsDroppedAsSoonAsACheckSaysItNoLongerLeadsHere() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean moved = new java.util.concurrent.atomic.AtomicBoolean();
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(), url -> {
            if (moved.get()) return new ProbeResult(false, 0, 3, "CONNECT_TIMEOUT");
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        }, null);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        routes.prepare(claim);
        moved.set(true);
        age(routes, PlayerHostRoutes.WINDOW_MILLIS + 1);
        routes.prepare(claim);
        assertNull(routes.trustedBase(claim));
    }

    /** Makes everything the routes remember this much older. */
    @SuppressWarnings("unchecked")
    private static void age(PlayerHostRoutes routes, long millis) throws Exception {
        var field = PlayerHostRoutes.class.getDeclaredField("entries");
        field.setAccessible(true);
        ((java.util.Map<String, PlayerHostRoutes.Entry>) field.get(routes)).replaceAll((key, entry) ->
                new PlayerHostRoutes.Entry(entry.address(), entry.trust(), entry.detail(), entry.atMillis() - millis,
                        entry.checked()));
        var postponed = PlayerHostRoutes.class.getDeclaredField("postponed");
        postponed.setAccessible(true);
        ((java.util.Map<String, Long>) postponed.get(routes)).replaceAll((key, until) -> until - millis);
    }

    @Test
    void aPublicNameAnsweredBySomeoneElseIsNotUsed() {
        // The outside request got HTTP 200 from somebody, but never arrived at this server.
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(),
                url -> new ProbeResult(true, 200, 20, null), null);
        HostPort claim = HostPort.parse("someone-else.example.com", 25565);
        routes.prepare(claim);
        assertNull(routes.trustedBase(claim));
        assertTrue(connections.isEmpty());
    }

    @Test
    void withoutAnOutsideCheckerAPublicClaimIsRefusedWithoutContact() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"))), List.of(), null, null);
        for (String host : new String[]{"play.example.com", "8.8.8.8", "2606:4700::1111"}) {
            HostPort claim = HostPort.parse(host, port);
            routes.prepare(claim);
            assertNull(routes.trustedBase(claim), host);
        }
        assertTrue(connections.isEmpty());
        assertTrue(lookups.isEmpty());
    }

    @Test
    void numericLookalikesOfLoopbackAreRefused() {
        // Forms some resolvers read as 127.0.0.1. None is a plain dotted quad, so none is an address here.
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("127.0.0.1"))), List.of(), NEVER_ARRIVES,
                name -> new InetAddress[]{ip("127.0.0.1")});
        for (String host : new String[]{"2130706433", "127.1", "0x7f.0.0.1", "0177.0.0.1", "127.0.0.01", "017700000001"}) {
            HostPort claim = HostPort.parse(host, port);
            if (claim == null) continue;
            assertEquals(PlayerHostRoutes.Step.REFUSE, routes.plan(claim).step(), host);
            routes.prepare(claim);
            assertNull(routes.trustedBase(claim), host);
        }
        assertTrue(connections.isEmpty());
        assertTrue(lookups.isEmpty());
        assertTrue(outsideUrls.isEmpty());
    }

    @Test
    void aLocalNameIsUsedOnlyWhenEveryAddressItHasIsOurs() {
        LocalListeners listeners = listeners("0.0.0.0", Set.of(ip("127.0.0.1"), ip("192.168.1.20")));
        // Leads here: the request is sent to the address, not to the name.
        PlayerHostRoutes ours = routes(listeners, List.of(), NEVER_ARRIVES, name -> new InetAddress[]{ip("127.0.0.1")});
        HostPort claim = HostPort.parse("gameserver.lan", port);
        ours.prepare(claim);
        assertEquals("http://gameserver.lan:" + port, ours.trustedBase(claim));
        assertEquals(List.of(new InetSocketAddress(ip("127.0.0.1"), port)), connections);
        assertFalse(connections.get(0).isUnresolved());
        assertTrue(outsideUrls.isEmpty(), "a local name is never told to the outside checker");

        // Leads elsewhere, or here and elsewhere: nothing is contacted.
        connections.clear();
        for (InetAddress[] answer : new InetAddress[][]{{ip("192.168.1.1")}, {ip("127.0.0.1"), ip("192.168.1.1")},
                {ip("169.254.169.254")}, {}}) {
            PlayerHostRoutes elsewhere = routes(listeners, List.of(), NEVER_ARRIVES, name -> answer);
            HostPort other = HostPort.parse("nas.lan", port);
            elsewhere.prepare(other);
            assertNull(elsewhere.trustedBase(other));
        }
        assertTrue(connections.isEmpty(), "no local destination but our own was contacted: " + connections);
        assertTrue(outsideUrls.isEmpty());
    }

    @Test
    void localhostIsOurLoopbackListenerAndIsNotLookedUp() {
        PlayerHostRoutes routes = loopbackRoutes();
        HostPort claim = HostPort.parse("localhost", port);
        routes.prepare(claim);
        assertEquals("http://localhost:" + port, routes.trustedBase(claim));
        assertTrue(lookups.isEmpty());
        assertEquals(List.of(new InetSocketAddress(ip("127.0.0.1"), port)), connections);
    }

    @Test
    void anAlreadyConfirmedRouteNeedsNoRequestAtAll() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of("play.example.com:25565"), null, null);
        HostPort known = HostPort.parse("play.example.com", 25565);
        routes.prepare(known);
        assertEquals("http://play.example.com:25565", routes.trustedBase(known));
        // The same host on another port is a different claim.
        HostPort otherPort = HostPort.parse("play.example.com", 8080);
        routes.prepare(otherPort);
        assertNull(routes.trustedBase(otherPort));
        assertTrue(connections.isEmpty());
        assertTrue(lookups.isEmpty());
    }

    @Test
    void anOwnListenerThatDoesNotAnswerAsAPackRouteIsNotUsed() {
        // The machine owns the address and the port is "bound", but our handler is not on it.
        LocalListeners elsewhere = new LocalListeners(
                () -> List.of(new InetSocketAddress(ip("127.0.0.1"), 9)), Set::of);
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, Runnable::run, null, elsewhere, List::of,
                (destination, path, timeout) -> connections.add(destination), InetAddress::getAllByName);
        HostPort claim = HostPort.parse("127.0.0.1", 9);
        routes.prepare(claim);
        assertNull(routes.trustedBase(claim), "the request was sent but never seen arriving");
        assertEquals(PlayerHostRoutes.Trust.UNTRUSTED, routes.snapshot().get(0).trust());
    }

    @Test
    void theProductionTransportRefusesAnUnresolvedDestination() {
        IOException refused = org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () ->
                PinnedTransport.SOCKET.get(InetSocketAddress.createUnresolved("example.invalid", 80), "/x", 200));
        assertTrue(refused.getMessage().contains("resolved"));
        assertFalse(verifier.reachesThisServer(InetSocketAddress.createUnresolved("example.invalid", 80),
                GamePortPackService.VERIFY_PREFIX, recording, 200));
        assertTrue(connections.isEmpty());
    }

    @Test
    void checksAreBoundedAndNotRepeatedPerAddress() {
        AtomicInteger outside = new AtomicInteger();
        List<Runnable> queued = new ArrayList<>();
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, queued::add, url -> {
            outside.incrementAndGet();
            return new ProbeResult(false, 0, 0, "CONNECT_TIMEOUT");
        }, listeners("0.0.0.0", Set.of()), List::of, recording, InetAddress::getAllByName);
        for (int index = 0; index < 200; index++) routes.prepare(HostPort.parse("h" + index + ".example.com", 25565));
        assertEquals(PlayerHostRoutes.MAX_CHECKS_PER_WINDOW, routes.snapshot().size(),
                "a flood of invented host names starts a fixed number of checks");
        routes.prepare(HostPort.parse("h0.example.com", 25565));
        assertEquals(PlayerHostRoutes.MAX_CHECKS_PER_WINDOW, queued.size());
        queued.forEach(Runnable::run);
        assertEquals(PlayerHostRoutes.MAX_OUTSIDE_CHECKS_PER_WINDOW, outside.get(),
                "and a smaller fixed number of outside checks");
        assertTrue(connections.isEmpty());
    }

    // ------------------------------------------------------------------
    // A listener that only accepts connections carrying a PROXY header
    // ------------------------------------------------------------------

    @Test
    void onAProxyProtocolListenerOurOwnListenerIsNeverRequestedDirectly() {
        PlayerHostRoutes routes = loopbackRoutes();
        routes.setProxyProtocolListener(() -> true);
        HostPort ours = HostPort.parse("127.0.0.1", port);
        routes.prepare(ours);
        assertNull(routes.trustedBase(ours));
        assertTrue(connections.isEmpty(), "a direct request would only make the PROXY decoder throw: " + connections);
        PlayerHostRoutes.Entry entry = routes.snapshot().get(0);
        assertEquals(PlayerHostRoutes.Trust.UNTRUSTED, entry.trust());
        assertTrue(entry.detail().contains("PROXY header"), entry.detail());
    }

    @Test
    void onAProxyProtocolListenerOurOwnAddressIsNeitherRequestedNorCheckedFromOutside() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of(ip("8.8.8.8"))), List.of(), url -> {
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        }, null);
        routes.setProxyProtocolListener(() -> true);
        HostPort claim = HostPort.parse("8.8.8.8", port);
        routes.prepare(claim);
        // No player reaches this listener directly through the decoder, and an outside request
        // to it would arrive without a header and be refused, so neither is sent.
        assertTrue(connections.isEmpty(), "not requested directly: " + connections);
        assertTrue(outsideUrls.isEmpty(), "no outside check that cannot pass: " + outsideUrls);
        assertEquals(null, routes.trustedBase(claim));
    }

    @Test
    void aFrontEndThatPassesNoWebRequestIsNamedAsTheCause() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(),
                url -> new ProbeResult(false, 0, 3, "FETCH_FAILED"), null);
        routes.setProxyProtocolListener(() -> true);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        routes.prepare(claim);
        String detail = routes.snapshot().get(0).detail();
        assertTrue(detail.contains("front-end"), detail);
        assertTrue(detail.contains("PROXY header"), detail);
        assertFalse(detail.contains("another proxy plugin"), "no other plugin is involved here: " + detail);
    }

    @Test
    void withoutAProxyProtocolListenerTheWordingIsUnchanged() {
        PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(),
                url -> new ProbeResult(false, 0, 3, "FETCH_FAILED"), null);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        routes.prepare(claim);
        String detail = routes.snapshot().get(0).detail();
        assertFalse(detail.contains("PROXY header"), detail);
    }

    @Test
    void anAddressIsCheckedOnlyWhenTheRequestGotAsFarAsIt() {
        PlayerHostRoutes blocked = routes(listeners("0.0.0.0", Set.of()), List.of(),
                url -> new ProbeResult(false, 0, 3, "FETCH_FAILED"), null);
        HostPort claim = HostPort.parse("play.example.com", 25565);
        blocked.prepare(claim);
        assertTrue(blocked.snapshot().get(0).checked(), "the outside request reached it and got no web answer");

        PlayerHostRoutes checkerDown = routes(listeners("0.0.0.0", Set.of()), List.of(), url -> {
            throw new java.io.IOException("magmaguy.com is down");
        }, null);
        checkerDown.prepare(claim);
        PlayerHostRoutes.Entry entry = checkerDown.snapshot().get(0);
        assertEquals(PlayerHostRoutes.Trust.UNTRUSTED, entry.trust());
        assertFalse(entry.checked(), "no request reached the address, so it says nothing about it: " + entry.detail());

        for (String neverReached : new String[]{"ENOTFOUND", "PRIVATE_HOST_REJECTED", "SOMETHING_NEW"}) {
            PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(),
                    url -> new ProbeResult(false, 0, 3, neverReached), null);
            routes.prepare(claim);
            assertFalse(routes.snapshot().get(0).checked(), neverReached);
        }
        for (String reached : new String[]{"CONNECT_TIMEOUT", "CONNECT_FAILED"}) {
            PlayerHostRoutes routes = routes(listeners("0.0.0.0", Set.of()), List.of(),
                    url -> new ProbeResult(false, 0, 3, reached), null);
            routes.prepare(claim);
            assertTrue(routes.snapshot().get(0).checked(), reached);
        }
        // Something else answered at the address: the request reached it.
        PlayerHostRoutes elsewhere = routes(listeners("0.0.0.0", Set.of()), List.of(),
                url -> new ProbeResult(true, 200, 3, null), null);
        elsewhere.prepare(claim);
        assertTrue(elsewhere.snapshot().get(0).checked());
        // It arrived here but was refused: the address works, so it is not blamed.
        PlayerHostRoutes arrivedRefused = routes(listeners("0.0.0.0", Set.of()), List.of(), url -> {
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 404, 3, null);
        }, null);
        arrivedRefused.prepare(claim);
        assertFalse(arrivedRefused.snapshot().get(0).checked());
    }

    @Test
    void forgettingEverythingDropsConfirmedAddressesAndChecksStillRunning() {
        List<Runnable> queued = new ArrayList<>();
        RouteVerifier.OutsideProbe arrives = url -> {
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        };
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, queued::add, arrives,
                listeners("0.0.0.0", Set.of()), List::of, recording, name -> {
                    throw new UnknownHostException(name);
                });
        HostPort first = HostPort.parse("play.example.com", 25565);
        routes.prepare(first);
        queued.remove(0).run();
        assertEquals("http://play.example.com:25565", routes.trustedBase(first));

        HostPort second = HostPort.parse("other.example.com", 25565);
        routes.prepare(second);
        // The platform reloads while the second check is still waiting to run.
        routes.forgetAll();
        assertNull(routes.trustedBase(first), "confirmed under the old settings, so checked again");
        queued.remove(0).run();
        assertNull(routes.trustedBase(second), "a check started before the reload records nothing");
        // It starts a fresh check under the new settings, which reports when it finishes.
        assertEquals(1, queued.size(), "the address is checked again");
        List<PlayerHostRoutes.Entry> told = new ArrayList<>();
        routes.setOnChecked(told::add);
        queued.remove(0).run();
        assertEquals("http://other.example.com:25565", routes.trustedBase(second));
        assertEquals(1, told.size(), "the fresh check is reported, so waiting offers are resent");
    }

    @Test
    void aCheckAReloadMadeStaleWaitsWhileThePortIsNotServed() {
        List<Runnable> queued = new ArrayList<>();
        AtomicInteger probes = new AtomicInteger();
        RouteVerifier.OutsideProbe arrives = url -> {
            probes.incrementAndGet();
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        };
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, queued::add, arrives,
                listeners("0.0.0.0", Set.of()), List::of, recording, name -> {
                    throw new UnknownHostException(name);
                });
        java.util.concurrent.atomic.AtomicBoolean served = new java.util.concurrent.atomic.AtomicBoolean(true);
        routes.setPortServed(served::get);
        List<PlayerHostRoutes.Entry> told = new ArrayList<>();
        routes.setOnChecked(told::add);
        HostPort address = HostPort.parse("play.example.com", 25565);
        routes.prepare(address);

        // BungeeCord's greload: the listeners close, the settings reload, and the new listeners
        // carry no pack hosting until it attaches again.
        served.set(false);
        routes.forgetAll();
        queued.remove(0).run();
        assertEquals(1, probes.get());
        assertTrue(queued.isEmpty(), "no check is sent to a port that serves no pack request");
        assertTrue(told.isEmpty(), "and nothing is recorded against the address");
        assertNull(routes.trustedBase(address));
        assertTrue(routes.snapshot().isEmpty());

        served.set(true);
        routes.portServedAgain();
        assertEquals(1, queued.size(), "checked once the port is served again");
        queued.remove(0).run();
        assertEquals("http://play.example.com:25565", routes.trustedBase(address));
        assertEquals(1, told.size(), "and reported, so offers waiting on it are resent");
        // With its result forgotten, only a leftover wait could start another check.
        routes.forgetAll();
        routes.portServedAgain();
        assertTrue(queued.isEmpty(), "an address waits for one round only");
    }

    @Test
    void aStaleCheckThatCannotStartAgainIsStillReported() {
        List<Runnable> queued = new ArrayList<>();
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, queued::add, NEVER_ARRIVES,
                listeners("0.0.0.0", Set.of()), List::of, recording, name -> {
                    throw new UnknownHostException(name);
                });
        List<PlayerHostRoutes.Entry> told = new ArrayList<>();
        routes.setOnChecked(told::add);
        HostPort address = HostPort.parse("play.example.com", 25565);
        routes.prepare(address);
        for (int index = 1; index < PlayerHostRoutes.MAX_CHECKS_PER_WINDOW; index++) {
            routes.prepare(HostPort.parse("h" + index + ".example.com", 25565));
        }
        routes.forgetAll();
        queued.remove(0).run();

        assertEquals(PlayerHostRoutes.MAX_CHECKS_PER_WINDOW - 1, queued.size(), "no check left to start");
        assertEquals(1, told.size(), "an offer waiting on the address is resent instead of waiting for nothing");
        PlayerHostRoutes.Entry entry = told.get(0);
        assertEquals(address, entry.address());
        assertEquals(PlayerHostRoutes.Trust.UNTRUSTED, entry.trust());
        assertFalse(entry.checked(), "no request was sent, so the front-end is not blamed");

        // A first check refused the same way stays silent, as before: no offer is waiting on it.
        routes.prepare(HostPort.parse("new.example.com", 25565));
        assertEquals(1, told.size());
    }

    /** Routes whose checks wait in {@code queued} and whose outside requests always arrive here. */
    private PlayerHostRoutes queuedRoutes(List<Runnable> queued) {
        RouteVerifier.OutsideProbe arrives = url -> {
            assertTrue(verifier.observe(url.substring(url.lastIndexOf('-') + 1)));
            return new ProbeResult(true, 200, 20, null);
        };
        return new PlayerHostRoutes(verifier, queued::add, arrives, listeners("0.0.0.0", Set.of()), List::of,
                recording, name -> {
                    throw new UnknownHostException(name);
                });
    }

    @Test
    void aCheckRunningWhenThePortStopsBeingServedCountsForNothingUntilItIsServedAgain() {
        List<Runnable> queued = new ArrayList<>();
        PlayerHostRoutes routes = queuedRoutes(queued);
        java.util.concurrent.atomic.AtomicBoolean served = new java.util.concurrent.atomic.AtomicBoolean(true);
        routes.setPortServed(served::get);
        List<PlayerHostRoutes.Entry> told = new ArrayList<>();
        routes.setOnChecked(told::add);
        HostPort address = HostPort.parse("play.example.com", 25565);
        routes.prepare(address);
        assertTrue(routes.isChecking(address));

        // The listener closes (BungeeCord's greload, before it says it reloaded) while the check is out.
        served.set(false);
        routes.portUnserved(false);
        queued.remove(0).run();
        assertTrue(told.isEmpty(), "a check that may have reached a port without pack hosting records nothing");
        assertTrue(queued.isEmpty());
        assertFalse(routes.isChecking(address), "and leaves no check marked as running");

        served.set(true);
        routes.portServedAgain();
        assertEquals(1, queued.size(), "checked once the port is served again");
        queued.remove(0).run();
        assertEquals("http://play.example.com:25565", routes.trustedBase(address));
        assertEquals(1, told.size());
    }

    @Test
    void aCheckThatEndsAfterThePortIsServedAgainIsRunAgainAtOnce() {
        List<Runnable> queued = new ArrayList<>();
        PlayerHostRoutes routes = queuedRoutes(queued);
        java.util.concurrent.atomic.AtomicBoolean served = new java.util.concurrent.atomic.AtomicBoolean(true);
        routes.setPortServed(served::get);
        List<PlayerHostRoutes.Entry> told = new ArrayList<>();
        routes.setOnChecked(told::add);
        HostPort address = HostPort.parse("play.example.com", 25565);
        routes.prepare(address);

        // The port goes and comes back while the check is still out; nothing was waiting yet.
        served.set(false);
        routes.portUnserved(false);
        served.set(true);
        routes.portServedAgain();
        assertEquals(1, queued.size());
        queued.remove(0).run();
        assertEquals(1, queued.size(), "its own in-progress mark does not stop the check that replaces it");
        assertTrue(told.isEmpty());
        queued.remove(0).run();
        assertEquals("http://play.example.com:25565", routes.trustedBase(address));
        assertEquals(1, told.size());
    }

    @Test
    void addressesWaitingForAPortThatWillNotBeServedAreDropped() {
        List<Runnable> queued = new ArrayList<>();
        PlayerHostRoutes routes = queuedRoutes(queued);
        java.util.concurrent.atomic.AtomicBoolean served = new java.util.concurrent.atomic.AtomicBoolean(true);
        routes.setPortServed(served::get);
        routes.prepare(HostPort.parse("play.example.com", 25565));
        served.set(false);
        routes.portUnserved(false);
        queued.remove(0).run();
        // Pack hosting could not be attached again.
        routes.portUnserved(true);
        served.set(true);
        routes.portServedAgain();
        assertTrue(queued.isEmpty(), "a later re-attach does not check addresses from long before");
    }
}
