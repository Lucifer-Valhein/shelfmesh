package dev.shelfmesh.core.http;

import java.util.Map;

/**
 * Injectable zero-dependency HTTP transport abstraction.
 * Defaults to {@link JdkHttpTransport} (Java 25 HttpClient) in production,
 * and allows deterministic in-memory stubbing in JUnit 5 TCK tests.
 */
@FunctionalInterface
public interface HttpTransport {

    HttpResponse send(HttpRequest request);

    record HttpRequest(
            String method,
            String url,
            Map<String, String> headers,
            String body
    ) {
        public HttpRequest {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }

        public static HttpRequest get(String url, Map<String, String> headers) {
            return new HttpRequest("GET", url, headers, null);
        }

        public static HttpRequest post(String url, Map<String, String> headers, String body) {
            return new HttpRequest("POST", url, headers, body);
        }

        public static HttpRequest put(String url, Map<String, String> headers, String body) {
            return new HttpRequest("PUT", url, headers, body);
        }

        public static HttpRequest patch(String url, Map<String, String> headers, String body) {
            return new HttpRequest("PATCH", url, headers, body);
        }

        public static HttpRequest delete(String url, Map<String, String> headers) {
            return new HttpRequest("DELETE", url, headers, null);
        }
    }

    record HttpResponse(
            int statusCode,
            Map<String, String> headers,
            String body
    ) {
        public HttpResponse {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            body = body == null ? "" : body;
        }

        public boolean is2xx() {
            return statusCode >= 200 && statusCode < 300;
        }
    }
}
