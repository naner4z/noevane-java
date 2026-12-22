import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

// Use the existing Tracer in an instrumented application. This standalone example
// owns its provider only to make the HTTP/protobuf transport reproducible.
public final class OtlpExample {
    public static void main(String[] args) throws Exception {
        int port = args.length == 0 ? 4319 : Integer.parseInt(args[0]);
        String session = "otel-java-" + UUID.randomUUID();
        var exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint("http://127.0.0.1:" + port + "/v1/traces").build();
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            Tracer tracer = provider.get("invoice-service");
            Span turn = start(tracer, session, "invoke_agent");
            try (Scope ignored = turn.makeCurrent()) {
                Span tool = start(tracer, session, "execute_tool");
                try {
                    tool.setAttribute("gen_ai.tool.name", "lookupInvoice");
                    Thread.sleep(5);
                    tool.setAttribute("noevane.result_bytes", 128L).setStatus(StatusCode.OK);
                } finally {
                    tool.end();
                }
                Span call = start(tracer, session, "chat");
                try {
                    call.setAttribute("gen_ai.provider.name", "local");
                    call.setAttribute("gen_ai.request.model", "billing");
                    Thread.sleep(10);
                    call.setAttribute("gen_ai.response.model", "billing-v1");
                    call.setAttribute("gen_ai.usage.input_tokens", 720L);
                    call.setAttribute("gen_ai.usage.output_tokens", 26L);
                    call.setAttribute("gen_ai.usage.cache_read.input_tokens", 500L);
                    call.setAttribute("noevane.context_limit", 8192L);
                    call.setStatus(StatusCode.OK);
                } catch (Exception error) {
                    call.setStatus(StatusCode.ERROR);
                    throw error;
                } finally {
                    call.end();
                }
                turn.setStatus(StatusCode.OK);
            } finally {
                turn.end();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);
        }
        System.out.println("noevane report otlp/" + session);
    }

    private static Span start(Tracer tracer, String session, String operation) {
        return tracer.spanBuilder(operation)
                .setAttribute("gen_ai.operation.name", operation)
                .setAttribute("gen_ai.agent.name", "invoice-service")
                .setAttribute("gen_ai.conversation.id", session)
                .startSpan();
    }
}
