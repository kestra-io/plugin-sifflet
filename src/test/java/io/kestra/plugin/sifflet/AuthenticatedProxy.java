package io.kestra.plugin.sifflet;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

/**
 * Raw loopback proxy (the JDK HttpServer cannot handle CONNECT). Answers 407 until the right Proxy-Authorization arrives.
 * Then a CONNECT tunnel is dropped, while a plain request gets the canned response.
 */
final class AuthenticatedProxy implements AutoCloseable {
    static final String PASSWORD = "s3cret";
    static final String EXPECTED_AUTH = "Basic " + Base64.getEncoder().encodeToString(("kestra:" + PASSWORD).getBytes(StandardCharsets.UTF_8));

    static ProxyConfiguration httpProxy(int port, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(port))
            .username(Property.ofValue("kestra"))
            .password(Property.ofValue(password))
            .build();
    }

    private final ServerSocket server;
    private final int cannedStatus;
    private final String cannedBody;
    private final AtomicReference<String> requestLine = new AtomicReference<>();
    private final AtomicReference<String> proxyAuth = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final CountDownLatch latch = new CountDownLatch(1);

    AuthenticatedProxy(int cannedStatus, String cannedBody) throws IOException {
        this.cannedStatus = cannedStatus;
        this.cannedBody = cannedBody;
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var acceptor = new Thread(() ->
        {
            while (!server.isClosed()) {
                try {
                    var socket = server.accept();
                    var worker = new Thread(() -> serve(socket));
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    AuthenticatedProxy() throws IOException {
        this(200, "{}");
    }

    int port() {
        return server.getLocalPort();
    }

    /** Request line of the first request received with the right credentials, e.g. `CONNECT host:443 HTTP/1.1`. */
    String awaitAuthenticatedRequestLine() throws InterruptedException {
        assertThat(latch.await(10, TimeUnit.SECONDS), is(true));
        assertThat(proxyAuth.get(), is(EXPECTED_AUTH));
        return requestLine.get();
    }

    String forwardedAuthorization() {
        return authorization.get();
    }

    private void serve(Socket socket) {
        try (socket) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            var out = socket.getOutputStream();
            while (true) {
                var line = in.readLine();
                if (line == null) {
                    return;
                }
                String header;
                String auth = null;
                String bearer = null;
                while ((header = in.readLine()) != null && !header.isEmpty()) {
                    if (header.regionMatches(true, 0, "Proxy-Authorization:", 0, 20)) {
                        auth = header.substring(20).trim();
                    } else if (header.regionMatches(true, 0, "Authorization:", 0, 14)) {
                        bearer = header.substring(14).trim();
                    }
                }
                if (!EXPECTED_AUTH.equals(auth)) {
                    out.write("HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"x\"\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    continue;
                }
                requestLine.set(line);
                proxyAuth.set(auth);
                authorization.set(bearer);
                latch.countDown();
                if (line.startsWith("CONNECT ")) {
                    return;
                }
                var body = cannedBody.getBytes(StandardCharsets.UTF_8);
                out.write(
                    ("HTTP/1.1 " + cannedStatus + " Status\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1)
                );
                out.write(body);
                out.flush();
                return;
            }
        } catch (IOException ignored) {
            // the client closes the connection once the test is done
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
