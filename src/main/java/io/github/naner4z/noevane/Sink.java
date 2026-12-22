package io.github.naner4z.noevane;

import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/** Called only by the delivery thread. A thrown exception rejects the batch. */
@FunctionalInterface
interface Sink extends Closeable {
    void write(List<String> lines) throws IOException, InterruptedException;

    @Override
    default void close() throws IOException {}

    static Sink local(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid local port");
        }
        URI base = URI.create("http://127.0.0.1:" + port);
        Duration timeout = Duration.ofSeconds(2);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpRequest marker = HttpRequest.newBuilder(base.resolve("/api/collectors"))
                .timeout(timeout).GET().build();
        return lines -> {
            // Detect accidental port conflicts. This is not authentication.
            HttpResponse<Void> check = client.send(marker, HttpResponse.BodyHandlers.discarding());
            if (check.statusCode() != 200
                    || check.headers().firstValue("Connection").orElse("").equalsIgnoreCase("close")
                    || !check.headers().firstValue("X-Noevane").orElse("").equals("1")) {
                throw new IOException("Expected a local Noevane collector");
            }
            HttpRequest request = HttpRequest.newBuilder(base.resolve("/api/ingest?format=native"))
                    .timeout(timeout)
                    .header("Content-Type", "application/x-ndjson")
                    .POST(HttpRequest.BodyPublishers.ofString(String.join("\n", lines)))
                    .build();
            if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() != 200) {
                throw new IOException("Event batch not acknowledged");
            }
        };
    }

    static Sink newFile(Path path) throws IOException {
        Set<OpenOption> options = Set.of(
                StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
        FileChannel file = path.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? FileChannel.open(path, options, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")))
                : FileChannel.open(path, options);
        return new Sink() {
            @Override
            public void write(List<String> lines) throws IOException {
                ByteBuffer data = StandardCharsets.UTF_8.encode(String.join("\n", lines) + "\n");
                try {
                    while (data.hasRemaining()) {
                        file.write(data);
                    }
                } catch (IOException e) {
                    // Never append more records behind a potentially incomplete line.
                    file.close();
                    throw e;
                }
            }

            @Override
            public void close() throws IOException {
                file.close();
            }
        };
    }
}
