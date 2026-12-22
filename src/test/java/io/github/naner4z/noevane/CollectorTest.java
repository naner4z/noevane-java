package io.github.naner4z.noevane;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CollectorTest {
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private int port;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
    }

    private void respond(String marker, int status) {
        server.createContext("/", exchange -> {
            try {
                var uri = exchange.getRequestURI();
                requests.add(exchange.getRequestMethod() + " " + uri);
                if (uri.getPath().equals("/api/collectors")) {
                    if (marker.equals("redirect")) {
                        exchange.getResponseHeaders().add("Location", "/unexpected");
                        exchange.sendResponseHeaders(302, -1);
                    } else {
                        if (!marker.isEmpty()) {
                            exchange.getResponseHeaders().add("X-Noevane", marker);
                        }
                        exchange.sendResponseHeaders(200, -1);
                    }
                } else {
                    String mime = exchange.getRequestHeaders().getFirst("Content-Type");
                    if ("application/x-ndjson".equals(mime)) {
                        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    }
                    exchange.getResponseHeaders().add("Location", "/unexpected");
                    exchange.sendResponseHeaders(status, -1);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Noevane send(int target) {
        Noevane client = new Noevane(target);
        try (client) {
            client.session("invoice-测试", "worker").model("billing").usage(13, 4).ok().close();
        }
        assertEquals(0, client.pending());
        return client;
    }

    @Test
    void sendsOnlyAfterCheckingTheLocalMarker() throws IOException {
        respond("1", 200);
        var client = send(port);
        assertEquals(1, client.delivered());
        assertEquals(0, client.dropped());
        assertEquals(List.of("GET /api/collectors", "POST /api/ingest?format=native"), requests);
        assertEquals(1, bodies.size());
        var row = new ObjectMapper().readTree(bodies.get(0));
        assertEquals("invoice-测试", row.path("session_id").asText());
        assertEquals(13, row.path("input_tokens").asInt());
        assertEquals(4, row.path("output_tokens").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unexpected", "redirect"})
    void unrelatedListenersGetNoEventData(String marker) {
        respond(marker, 200);
        assertEquals(1, send(port).dropped());
        assertEquals(List.of("GET /api/collectors"), requests);
        assertTrue(bodies.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 400, 503})
    void neverFollowsPostRedirectsOrReportsFailuresAsDelivered(int status) {
        respond("1", status);
        var client = send(port);
        assertEquals(0, client.delivered());
        assertEquals(1, client.dropped());
        assertEquals(2, requests.size());
    }

    @Test
    void offlineCollectorDoesNotBreakBusinessCode() throws IOException {
        server.start();
        try (var unused = new ServerSocket()) {
            unused.bind(new InetSocketAddress("127.0.0.1", 0));
            port = unused.getLocalPort();
        }
        assertEquals(1, send(port).dropped());
    }
}
