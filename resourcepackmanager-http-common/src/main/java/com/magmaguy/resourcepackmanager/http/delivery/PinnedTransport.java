package com.magmaguy.resourcepackmanager.http.delivery;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Sends one HTTP GET to an exact socket address.
 *
 * <p>The destination is an already-resolved address: no name is looked up, no
 * proxy is used and no redirect is followed, so the request cannot end up
 * anywhere but the address the caller chose.</p>
 */
@FunctionalInterface
public interface PinnedTransport {

    /**
     * @param destination a resolved address; an unresolved one is refused
     * @param path        the request path, starting with {@code /}
     */
    void get(InetSocketAddress destination, String path, int timeoutMillis) throws IOException;

    /** The transport used in production: a plain socket. */
    PinnedTransport SOCKET = (destination, path, timeoutMillis) -> {
        if (destination == null || destination.isUnresolved() || destination.getAddress() == null) {
            throw new IOException("destination is not a resolved address");
        }
        if (path == null || !path.startsWith("/") || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0
                || path.indexOf(' ') >= 0) {
            throw new IOException("invalid request path");
        }
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            socket.setSoTimeout(timeoutMillis);
            socket.connect(new InetSocketAddress(destination.getAddress(), destination.getPort()), timeoutMillis);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: rspm-self-check\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            // The answer's content is irrelevant: what counts is the request being seen arriving.
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[256];
            int total = 0;
            int read;
            while (total < 2048 && (read = in.read(buffer)) >= 0) total += read;
        }
    };
}
