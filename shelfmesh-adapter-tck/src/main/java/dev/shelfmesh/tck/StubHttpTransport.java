package dev.shelfmesh.tck;

import dev.shelfmesh.core.http.HttpTransport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Deterministic in-memory {@link HttpTransport} for TCK &amp; protocol unit tests.
 * Captures every outgoing HTTP request (method, URL, auth/signature headers, body) for strict assertions.
 */
public final class StubHttpTransport implements HttpTransport {

    private final Function<HttpRequest, HttpResponse> handler;
    private final List<HttpRequest> recorded = new ArrayList<>();

    public StubHttpTransport(Function<HttpRequest, HttpResponse> handler) {
        this.handler = handler;
    }

    @Override
    public HttpResponse send(HttpRequest request) {
        recorded.add(request);
        return handler.apply(request);
    }

    public List<HttpRequest> recordedRequests() {
        return List.copyOf(recorded);
    }

    public static HttpResponse okJson(String json) {
        return new HttpResponse(200, Map.of("content-type", "application/json"), json);
    }

    public static HttpResponse status(int code, String body) {
        return new HttpResponse(code, Map.of("content-type", "application/json"), body);
    }
}
