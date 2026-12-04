package io.kestra.plugin.sifflet;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.sun.net.httpserver.HttpServer;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class RunRuleTest {
    private static final String HTTP_BASE_URL = "http://api.siffletdata.invalid";
    private static final String HTTPS_BASE_URL = "https://api.siffletdata.invalid";

    @Inject
    private RunContextFactory runContextFactory;

    private RunRule.RunRuleBuilder<?, ?> task(String ruleId, String baseUrl) {
        return RunRule.builder()
            .id("run-rule-" + UUID.randomUUID())
            .type(RunRule.class.getName())
            .apiKey("test-api-key")
            .ruleId(ruleId)
            .baseUrl(baseUrl)
            .requestTimeout(10);
    }

    @Test
    void httpsThroughAuthenticatedProxy() throws Exception {
        try (var proxy = new AuthenticatedProxy()) {
            var task = task("rule-https", HTTPS_BASE_URL)
                .proxy(AuthenticatedProxy.httpProxy(proxy.port(), AuthenticatedProxy.PASSWORD))
                .build();

            // the proxy drops the tunnel after the authenticated CONNECT, so the call itself fails
            assertThrows(Exception.class, () -> task.run(runContextFactory.of(Map.of())));

            assertThat(proxy.awaitAuthenticatedRequestLine(), is("CONNECT api.siffletdata.invalid:443 HTTP/1.1"));
        }
    }

    @Test
    void httpThroughAuthenticatedProxy() throws Exception {
        try (var proxy = new AuthenticatedProxy(200, "{\"status\":\"ok\"}")) {
            var task = task("rule-ok", HTTP_BASE_URL)
                .proxy(AuthenticatedProxy.httpProxy(proxy.port(), AuthenticatedProxy.PASSWORD))
                .build();

            var output = task.run(runContextFactory.of(Map.of()));

            assertThat(output.getStatus(), is("SUCCESS"));
            assertThat(output.getStatusCode(), is(200));
            assertThat(output.getRuleId(), is("rule-ok"));
            assertThat(output.getResponse(), is("{\"status\":\"ok\"}"));
            assertThat(proxy.awaitAuthenticatedRequestLine(), is("POST " + HTTP_BASE_URL + "/api/v1/rules/rule-ok/_run HTTP/1.1"));
            assertThat(proxy.forwardedAuthorization(), is("Bearer test-api-key"));
        }
    }

    @Test
    void httpThroughAuthenticatedProxyReturnsFailedOnServerError() throws Exception {
        try (var proxy = new AuthenticatedProxy(500, "{\"error\":\"boom\"}")) {
            var task = task("rule-ko", HTTP_BASE_URL)
                .proxy(AuthenticatedProxy.httpProxy(proxy.port(), AuthenticatedProxy.PASSWORD))
                .build();

            var output = task.run(runContextFactory.of(Map.of()));

            assertThat(output.getStatus(), is("FAILED"));
            assertThat(output.getStatusCode(), is(500));
            assertThat(output.getResponse(), is("{\"error\":\"boom\"}"));
        }
    }

    @Test
    void wrongProxyPasswordDoesNotSucceedAndIsNotLeaked() throws Exception {
        var wrongPassword = "wr0ng-p4ssw0rd";
        try (var proxy = new AuthenticatedProxy()) {
            var http = task("rule-407", HTTP_BASE_URL)
                .proxy(AuthenticatedProxy.httpProxy(proxy.port(), wrongPassword))
                .build();
            var httpsTask = task("rule-407", HTTPS_BASE_URL)
                .proxy(AuthenticatedProxy.httpProxy(proxy.port(), wrongPassword))
                .build();

            for (var task : new RunRule[] { http, httpsTask }) {
                try {
                    var output = task.run(runContextFactory.of(Map.of()));
                    assertThat(output.getStatus(), is("FAILED"));
                    assertThat(output.getStatusCode(), is(407));
                    assertThat(String.valueOf(output.getResponse()), not(containsString(wrongPassword)));
                } catch (Exception e) {
                    assertThat(String.valueOf(e.getMessage()), not(containsString(wrongPassword)));
                }
            }
        }
    }

    @Test
    void proxyAddressWithoutHttpTypeIsRejected() {
        var proxy = ProxyConfiguration.builder()
            .address(Property.ofValue("127.0.0.1"))
            .port(Property.ofValue(3128))
            .build();
        var task = task("rule-bad-proxy", HTTP_BASE_URL).proxy(proxy).build();

        var exception = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of(Map.of())));
        assertThat(exception.getMessage(), is("proxy.type must be HTTP when proxy.address is set (got DIRECT)"));
    }

    @Test
    void withoutProxyCallsTargetDirectly() throws Exception {
        var path = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            path.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            var body = "{\"started\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var output = task("rule-direct", "http://127.0.0.1:" + server.getAddress().getPort()).build()
                .run(runContextFactory.of(Map.of()));

            assertThat(output.getStatus(), is("SUCCESS"));
            assertThat(output.getStatusCode(), is(200));
            assertThat(output.getResponse(), is("{\"started\":true}"));
            assertThat(path.get(), is("POST /api/v1/rules/rule-direct/_run"));
            assertThat(authorization.get(), is("Bearer test-api-key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void redirectIsNotFollowed() throws Exception {
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            exchange.getResponseHeaders().add("Location", "/elsewhere");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            var output = task("rule-redirect", "http://127.0.0.1:" + server.getAddress().getPort()).build()
                .run(runContextFactory.of(Map.of()));

            assertThat(output.getStatus(), is("FAILED"));
            assertThat(output.getStatusCode(), is(302));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SIFFLET_API_KEY", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SIFFLET_RULE_ID", matches = ".+")
    void runWithRealCredentials() {
        RunContext runContext = runContextFactory.of(Map.of());

        String apiKey = System.getenv("SIFFLET_API_KEY");
        String ruleId = System.getenv("SIFFLET_RULE_ID");

        RunRule task = RunRule.builder()
            .id("test-task")
            .type(RunRule.class.getName())
            .apiKey(apiKey)
            .ruleId(ruleId)
            .build();

        assertDoesNotThrow(() ->
        {
            RunRule.Output output = task.run(runContext);
            assertThat(output.getRuleId(), is(ruleId));
            assertThat(output.getStatus(), is(notNullValue()));
            assertThat(output.getStatusCode(), is(notNullValue()));
            assertThat(output.getResponse(), is(notNullValue()));
        });
    }
}
