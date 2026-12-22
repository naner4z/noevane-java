package io.github.naner4z.noevane;

import static io.github.naner4z.noevane.Metadata.counter;
import static io.github.naner4z.noevane.Metadata.identifier;
import static io.github.naner4z.noevane.Metadata.label;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Share one closeable client per application. A session describes a single agent run.
 * No model credentials, request bodies or tool arguments are needed.
 */
public final class Noevane implements AutoCloseable {
    private static final String TRACE_PATTERN = "(?!0{32})[0-9a-f]{32}";
    private static final Pattern TRACE = Pattern.compile(TRACE_PATTERN);
    private static final Pattern HEADER = Pattern.compile(
            "00-(" + TRACE_PATTERN + ")-((?!0{16})[0-9a-f]{16})-([0-9a-f]{2})");

    private final Delivery delivery;

    /** Send to the local collector on 127.0.0.1:4319. */
    public Noevane() { this(4319); }

    /** Send to the loopback interface only. Proxies and redirects are disabled. */
    public Noevane(int port) { this(Sink.local(port)); }

    Noevane(Sink sink) { delivery = new Delivery(sink); }

    /** Create a new UTF-8 JSONL file. Existing paths are never replaced or appended to. */
    public static Noevane toFile(Path path) throws IOException {
        return new Noevane(Sink.newFile(path));
    }

    public long delivered() { return delivery.delivered(); }
    public long dropped() { return delivery.dropped(); }
    public long pending() { return delivery.pending(); }

    /**
     * Wait for events already submitted. A completed flush includes failed deliveries.
     * Check dropped() to distinguish success from failure.
     */
    public boolean flush(Duration timeout) throws InterruptedException {
        return delivery.flush(timeout);
    }

    /** Stop accepting new events and attempt a bounded drain of the queue. */
    @Override
    public void close() { delivery.close(); }

    public Session session(String sessionId, String agent) {
        return new Session(sessionId, agent, null, null, 1);
    }

    public Session session(String sessionId, String agent, String traceId) {
        return new Session(sessionId, agent, identifier(traceId), null, 1);
    }

    /** Accept a W3C v00 header from a trusted caller. Ignore malformed headers. */
    public Session sessionFromTraceparent(String sessionId, String agent, String traceparent) {
        Matcher header = HEADER.matcher(traceparent == null ? "" : traceparent);
        if (!header.matches()) {
            return session(sessionId, agent);
        }
        String trace = header.group(1);
        return new Session(sessionId, agent, trace, trace + "/" + header.group(2),
                Integer.parseInt(header.group(3), 16) & 1);
    }

    /** Immutable, safe to pass explicitly to downstream tasks and threads. */
    public final class Session {
        private final String id;
        private final String agent;
        private final String trace;
        private final String parent;
        private final int sampled;

        private Session(String id, String agent, String trace, String parent, int sampled) {
            this.id = identifier(id);
            this.agent = label(agent);
            this.trace = trace;
            this.parent = parent;
            this.sampled = sampled;
        }

        public Span model(String requested) { return new Span(this, "model", "requested_model", requested); }
        public Span tool(String name) { return new Span(this, "tool", "tool", name); }
        public Span turn(String name) { return new Span(this, "turn", "label", name); }
        public Span waitFor(String name) { return new Span(this, "wait", "label", name); }
        public Span span(String name) { return new Span(this, "span", "label", name); }

        /** Record a context compaction with known token counts. */
        public Span compression(long before, long after) {
            Span result = new Span(this, "context", "label", "compaction");
            result.fields.put("before_tokens", counter(before));
            result.fields.put("context_tokens", counter(after));
            return result;
        }
    }

    /** One execution interval. Keep one owner per span and close it when the call ends. */
    public final class Span implements AutoCloseable {
        private final Map<String, Object> fields = new LinkedHashMap<>();
        private final String id;
        private final String header;
        private final long start;
        private boolean ended;

        private Span(Session session, String kind, String field, String name) {
            String uuid = UUID.randomUUID().toString();
            if (session.trace != null && TRACE.matcher(session.trace).matches()) {
                String span = uuid.replace("-", "").substring(16);
                id = session.trace + "/" + span;
                header = "00-" + session.trace + "-" + span + "-0" + session.sampled;
            } else {
                id = uuid;
                header = null;
            }
            if (session.parent != null) {
                fields.put("parent_id", session.parent);
            }
            fields.put("session_id", session.id);
            fields.put("agent", session.agent);
            if (session.trace != null) {
                fields.put("trace_id", session.trace);
            }
            fields.put("id", id);
            fields.put("kind", kind);
            fields.put(field, label(name));
            Instant now = Instant.now();
            start = System.nanoTime();
            fields.put("start_ms", now.toEpochMilli());
            fields.put("start_offset_us", (now.getNano() / 1000) % 1000);
        }

        public String id() { return id; }
        public Optional<String> traceparent() { return Optional.ofNullable(header); }

        public Span parent(String eventId) {
            String parent = identifier(eventId);
            if (id.equals(parent)) {
                throw new IllegalArgumentException("A span cannot be its own parent");
            }
            fields.put("parent_id", parent);
            return this;
        }

        public Span servedBy(String provider, String model) {
            String validProvider = label(provider);
            fields.put("model", label(model));
            fields.put("provider", validProvider);
            return this;
        }

        /** Input includes cached tokens. Output includes reasoning tokens. */
        public Span usage(long input, long output) {
            counter(input);
            counter(output);
            return inputTokens(input).outputTokens(output);
        }

        public Span inputTokens(long tokens) { return count("input_tokens", tokens); }
        public Span outputTokens(long tokens) { return count("output_tokens", tokens); }
        public Span reasoning(long tokens) { return count("reasoning_tokens", tokens); }
        public Span resultBytes(long size) { return count("result_bytes", size); }

        public Span cache(long read, long write) {
            counter(read);
            counter(write);
            return count("cache_read_tokens", read).count("cache_write_tokens", write);
        }

        public Span context(long used, long limit) {
            if (limit == 0) {
                throw new IllegalArgumentException("Invalid context limit");
            }
            counter(limit);
            return count("context_tokens", used).count("context_limit", limit);
        }

        public Span attempts(int value) {
            if (value < 1 || value > 1_000_000) {
                throw new IllegalArgumentException("Invalid attempt count");
            }
            return count("attempts", value);
        }

        public Span finishReason(String reason) { return set("finish_reason", label(reason)); }
        public Span hasToolCall(boolean requested) { return set("has_tool_call", requested); }

        public Span costUsd(double amount) {
            if (!Double.isFinite(amount) || amount < 0 || amount > 1e8) {
                throw new IllegalArgumentException("Invalid cost");
            }
            return set("cost_usd", amount);
        }

        private Span set(String key, Object value) {
            fields.put(key, value);
            return this;
        }

        private Span count(String key, long value) { return set(key, counter(value)); }
        private long value(String key) { return (long) fields.getOrDefault(key, 0L); }

        private double elapsed() {
            return Math.round((System.nanoTime() - start) / 1000.0) / 1000.0;
        }

        public Span firstEvent() { fields.putIfAbsent("first_event_ms", elapsed()); return this; }
        public Span firstContent() { fields.putIfAbsent("first_content_ms", elapsed()); return this; }
        public Span ok() { return set("status", "ok"); }
        public Span error() { return set("status", "error"); }
        public Span cancelled() { return set("status", "cancelled"); }

        @Override
        public synchronized void close() {
            if (ended) {
                return;
            }
            ended = true;
            // Inconsistent provider subtotals must not invalidate the entire batch.
            if (fields.containsKey("input_tokens")
                    && value("cache_read_tokens") + value("cache_write_tokens") > value("input_tokens")) {
                fields.remove("cache_read_tokens");
                fields.remove("cache_write_tokens");
            }
            if (fields.containsKey("output_tokens") && value("reasoning_tokens") > value("output_tokens")) {
                fields.remove("reasoning_tokens");
            }
            fields.put("duration_ms", elapsed());
            delivery.submit(Metadata.json(fields));
        }
    }
}
