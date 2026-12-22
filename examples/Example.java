import io.github.naner4z.noevane.Noevane;
import java.nio.file.Path;
import java.util.UUID;

public final class Example {
    public static void main(String[] args) throws Exception {
        boolean localFile = args.length == 2 && args[0].equals("--file");
        if (!localFile && args.length > 1) {
            throw new IllegalArgumentException("Example [PORT | --file NEW_FILE]");
        }
        String trace = UUID.randomUUID().toString().replace("-", "");
        String id = "java-" + trace;
        Noevane client = localFile
                ? Noevane.toFile(Path.of(args[1]))
                : new Noevane(args.length == 0 ? 4319 : Integer.parseInt(args[0]));
        try (client) {
            var session = client.session(id, "invoice-service", trace);
            try (var turn = session.turn("invoice")) {
                try (var tool = session.tool("lookupInvoice").parent(turn.id())) {
                    Thread.sleep(5); // Replace with the real tool call.
                    tool.resultBytes(128).ok();
                }
                try (var call = session.model("billing").parent(turn.id())) {
                    try {
                        Thread.sleep(10); // Replace with a model call and its callbacks.
                        call.firstEvent().firstContent();
                        call.servedBy("local", "billing-v1").usage(720, 26).cache(500, 0);
                        call.context(720, 8192).ok();
                    } catch (Exception error) {
                        call.error();
                        throw error;
                    }
                }
                turn.ok();
            }
        }
        if (client.dropped() != 0 || client.pending() != 0) {
            throw new IllegalStateException("Check the Noevane destination");
        }
        if (localFile) {
            System.out.println("Wrote " + client.delivered() + " events to " + args[1]);
        } else {
            System.out.println("noevane trace " + trace);
        }
    }
}
