package io.github.naner4z.noevane;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NoevaneTest {
    private static final String TRACE = "01abcdef0123456789abcdef01234567";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void recordsOnlyStructuredFieldsInANewFile(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("events.jsonl");
        String id = "订单/\"🚀\\";
        Noevane client = Noevane.toFile(file);
        String parent;
        try (client) {
            var session = client.session(id, "invoice-service", TRACE);
            var turn = session.turn("invoice");
            parent = turn.id();
            try (turn) {
                try (var tool = session.tool("lookup").parent(parent)) {
                    tool.resultBytes(108).ok();
                }
                try (var step = session.model("alias").parent(parent)) {
                    step.servedBy("vendor", "model-v1").firstEvent().firstContent()
                            .usage(720, 26).cache(500, 0).reasoning(5).context(720, 8192)
                            .attempts(2).hasToolCall(false).finishReason("stop").costUsd(0.02).ok();
                }
                turn.ok();
            }
            turn.close();
            assertTrue(client.flush(Duration.ofSeconds(3)));
            assertEquals(3, Files.readAllLines(file).size());
        }
        assertEquals(3, client.delivered());
        assertEquals(0, client.dropped());
        assertEquals(0, client.pending());
        List<String> lines = Files.readAllLines(file);
        for (String line : lines) {
            JsonNode row = JSON.readTree(line);
            assertEquals(id, row.path("session_id").asText());
            assertEquals(TRACE, row.path("trace_id").asText());
            assertEquals("ok", row.path("status").asText());
            assertTrue(row.path("start_ms").asLong() > 0);
            assertTrue(row.has("start_offset_us") && row.get("start_offset_us").asInt() < 1000);
            assertFalse(row.has("node") || row.has("source") || row.has("text"));
        }
        assertEquals(108, JSON.readTree(lines.get(0)).path("result_bytes").asLong());
        JsonNode call = JSON.readTree(lines.get(1));
        assertEquals(parent, call.path("parent_id").asText());
        assertEquals(parent, JSON.readTree(lines.get(2)).path("id").asText());
        assertEquals("model-v1", call.path("model").asText());
        assertEquals("alias", call.path("requested_model").asText());
        assertEquals(500, call.path("cache_read_tokens").asInt());
        assertEquals(0, call.path("cache_write_tokens").asInt(-1));
        assertEquals(5, call.path("reasoning_tokens").asInt());
        assertEquals(720, call.path("context_tokens").asInt());
        assertEquals(8192, call.path("context_limit").asInt());
        assertEquals(2, call.path("attempts").asInt());
        assertFalse(call.path("has_tool_call").asBoolean(true));
        assertEquals("stop", call.path("finish_reason").asText());
        assertEquals(0.02, call.path("cost_usd").asDouble());
        assertTrue(call.path("first_event_ms").asDouble() <= call.path("first_content_ms").asDouble());
        assertTrue(call.path("first_content_ms").asDouble() <= call.path("duration_ms").asDouble());
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        }
        assertThrows(FileAlreadyExistsException.class, () -> Noevane.toFile(file));
        assertEquals(lines, Files.readAllLines(file));
    }

    @Test
    void forwardsOnlyValidTraceparentAndDoesNotInventLinks() throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        try (var client = record(rows)) {
            var run = client.session("billing", "api", TRACE);
            var parent = run.turn("request");
            String header = parent.traceparent().orElseThrow();
            assertTrue(header.matches("00-" + TRACE + "-[a-f0-9]{16}-01"));
            parent.ok().close();
            var worker = client.sessionFromTraceparent("remote", "worker", header.substring(0, 53) + "00");
            try (var task = worker.tool("lookup")) {
                assertThrows(IllegalArgumentException.class, () -> task.parent(" " + task.id()));
                assertTrue(task.traceparent().orElseThrow().endsWith("-00"));
                task.cancelled();
            }
            for (String bad : List.of("bad-header", header.replace(TRACE, "0".repeat(32)),
                    "00-" + TRACE + "-0000000000000000-01", "ff" + header.substring(2))) {
                var other = client.sessionFromTraceparent("other", "worker", bad);
                try (var job = other.waitFor("queue")) {
                    assertTrue(job.traceparent().isEmpty());
                }
            }
        }
        assertEquals(6, rows.size());
        assertEquals(rows.get(0).path("id"), rows.get(1).path("parent_id"));
        assertEquals("cancelled", rows.get(1).path("status").asText());
        for (JsonNode row : rows.subList(2, rows.size())) {
            assertFalse(row.has("trace_id") || row.has("parent_id") || row.has("status"));
        }
    }

    @Test
    void preservesMissingVersusZeroAndRemovesInvalidSubtotals() {
        List<JsonNode> rows = new ArrayList<>();
        try (var client = record(rows)) {
            var session = client.session("r", "agent");
            session.model("a").cache(80, 30).reasoning(15).usage(100, 12).error().close();
            session.model("b").inputTokens(0).close();
            session.model("c").outputTokens(0).close();
            session.compression(300, 120).ok().close();
        }
        JsonNode first = rows.get(0);
        assertEquals("error", first.path("status").asText());
        assertFalse(first.has("cache_read_tokens") || first.has("cache_write_tokens")
                || first.has("reasoning_tokens"));
        assertEquals(100, first.path("input_tokens").asInt());
        assertFalse(rows.get(1).has("output_tokens"));
        assertEquals(0, rows.get(1).path("input_tokens").asLong(-1));
        assertFalse(rows.get(2).has("input_tokens"));
        assertEquals(0, rows.get(2).path("output_tokens").asLong(-1));
        assertEquals(300, rows.get(3).path("before_tokens").asInt());
        assertEquals(120, rows.get(3).path("context_tokens").asInt());
    }

    @Test
    void rejectsBadMetadataWithoutExposingItOrChangingCounters() {
        assertThrows(IllegalArgumentException.class, () -> new Noevane(0));
        assertThrows(IllegalArgumentException.class, () -> new Noevane(65536));
        List<JsonNode> rows = new ArrayList<>();
        try (var client = record(rows)) {
            for (String bad : List.of(" ", "abc\n", "\uD800", "x".repeat(257),
                    "token=private-data", "[redacted]")) {
                var error = assertThrows(IllegalArgumentException.class, () -> client.session(bad, "a"));
                assertFalse(error.toString().contains("private-data"));
            }
            var session = client.session("id", "agent");
            try (var call = session.model("token=private-data").usage(5, 2)) {
                assertThrows(IllegalArgumentException.class, () -> call.usage(1, -1));
                assertThrows(IllegalArgumentException.class, () -> call.context(1, 0));
                assertThrows(IllegalArgumentException.class, () -> call.costUsd(Double.NaN));
                assertThrows(IllegalArgumentException.class, () -> call.attempts(0));
                assertThrows(IllegalArgumentException.class, () -> call.reasoning(1_000_000_000_001L));
                assertThrows(IllegalArgumentException.class, () -> call.parent("token=private-data"));
            }
        }
        assertEquals(5, rows.get(0).path("input_tokens").asInt());
        assertEquals("[redacted]", rows.get(0).path("requested_model").asText());
        assertFalse(rows.toString().contains("private-data"));
    }

    private static Noevane record(List<JsonNode> rows) {
        return new Noevane(lines -> {
            for (String line : lines) {
                rows.add(JSON.readTree(line));
            }
        });
    }
}
