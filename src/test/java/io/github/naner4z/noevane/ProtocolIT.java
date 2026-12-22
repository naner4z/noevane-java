package io.github.naner4z.noevane;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Optional live contract check. Run explicitly with mvn -Dtest=ProtocolIT test. */
class ProtocolIT {
    static final String TRACE = "123456789abcdef0123456789abcdef0";
    static final String SESSION = "订单/123";
    @TempDir Path work;

    private ProcessBuilder cli(String... args) {
        var command = new ArrayList<String>();
        command.add(System.getProperty("noevane.cli", "noevane"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(work.toFile());
        builder.environment().remove("NOEVANE_STORAGE");
        builder.environment().put("CLAUDE_CONFIG_DIR", work.resolve("claude").toString());
        builder.environment().put("CODEX_HOME", work.resolve("codex").toString());
        return builder.redirectError(ProcessBuilder.Redirect.INHERIT);
    }

    private JsonNode query(String... args) throws Exception {
        Path out = work.resolve("result.json");
        var process = cli(args).redirectOutput(out.toFile()).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "CLI timed out");
            assertEquals(0, process.exitValue());
            return new ObjectMapper().readTree(Files.readAllBytes(out));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void record(Noevane client) {
        try (client) {
            var session = client.session(SESSION, "invoice", TRACE);
            try (var turn = session.turn("invoice")) {
                session.tool("lookup").parent(turn.id()).resultBytes(128).ok().close();
                session.model("billing").parent(turn.id()).firstEvent().firstContent()
                        .servedBy("local", "billing-v1").usage(720, 26).cache(500, 0)
                        .context(720, 8192).ok().close();
                turn.ok();
            }
        }
        assertEquals(3, client.delivered());
        assertEquals(0, client.dropped());
    }

    @Test
    void fileAndHttpProduceTheSameUsageAndParentLinks() throws Exception {
        record(Noevane.toFile(work.resolve("run.jsonl")));
        JsonNode local = query("inspect", "run.jsonl", "--json").path("sessions").get(0);
        assertEquals(746, local.at("/usage/total_tokens").asInt());
        assertEquals(500, local.at("/usage/cache_read_tokens").asInt());
        int port;
        try (var listener = new ServerSocket()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            port = listener.getLocalPort();
        }
        var service = cli("serve", "--port", Integer.toString(port))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            for (int i = 0; i < 150; i++) {
                assertTrue(service.isAlive(), "Noevane collector exited");
                try (Socket probe = new Socket()) {
                    probe.connect(new InetSocketAddress("127.0.0.1", port), 100);
                    break;
                } catch (IOException unavailable) {
                    if (i == 149) {
                        throw unavailable;
                    }
                    Thread.sleep(50);
                }
            }
            record(new Noevane(port));
            JsonNode remote = query("report", "native/" + SESSION, "--json");
            assertEquals(local.get("usage"), remote.get("usage"));
            assertEquals(1, remote.at("/tool_stats/ok").asInt());
            assertEquals(720, remote.at("/context/peak_tokens").asInt());
            JsonNode trace = query("trace", TRACE, "--json");
            assertEquals(2, trace.at("/links/matched").asInt());
            assertEquals(3, trace.path("events").size());
        } finally {
            service.destroy();
            if (!service.waitFor(8, TimeUnit.SECONDS)) {
                service.destroyForcibly().waitFor(3, TimeUnit.SECONDS);
            }
        }
    }
}
