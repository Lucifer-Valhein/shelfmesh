package dev.shelfmesh.core.http;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Production {@link HttpTransport} backed by Java 25's native {@link HttpClient} and Virtual Threads.
 */
public final class JdkHttpTransport implements HttpTransport {

    private final HttpClient client;
    private final Duration requestTimeout;

    public JdkHttpTransport() {
        this(Duration.ofSeconds(15));
    }

    public JdkHttpTransport(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public HttpResponse send(HttpRequest request) {
        var builder = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(request.url()))
                .timeout(requestTimeout);

        request.headers().forEach(builder::header);

        var bodyPublisher = request.body() == null
                ? java.net.http.HttpRequest.BodyPublishers.noBody()
                : java.net.http.HttpRequest.BodyPublishers.ofString(request.body());

        builder.method(request.method(), bodyPublisher);

        try {
            var res = client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            Map<String, String> flatHeaders = new HashMap<>();
            res.headers().map().forEach((k, v) -> {
                if (!v.isEmpty()) {
                    flatHeaders.put(k.toLowerCase(), v.getFirst());
                }
            });
            return new HttpResponse(res.statusCode(), flatHeaders, res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("HTTP request interrupted: " + request.url(), e);
        } catch (IOException e) {
            throw new IllegalStateException("HTTP transport error for " + request.url() + ": " + e.getMessage(), e);
        }
    }
}
