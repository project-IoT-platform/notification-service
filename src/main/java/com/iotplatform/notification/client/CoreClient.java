package com.iotplatform.notification.client;

import com.fasterxml.jackson.databind.*;
import com.iotplatform.notification.exception.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class CoreClient {
    public static final long REQUEST_TIMEOUT_SECONDS = 10;
    public static final class Failure extends IllegalStateException {
        private final int status;

        Failure(int status, Throwable cause) {
            super(status == 0 ? "Core transport failure" : "Core HTTP " + status, cause);
            this.status = status;
        }

        public boolean temporary() {
            return status == 0 || status == 408 || status == 409 || status == 429 || status >= 500;
        }
    }

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String base, token;

    public CoreClient(String base, String token) {
        this.base = base.replaceAll("/+$", "");
        if (token == null || token.isBlank())
            throw new IllegalArgumentException("NOTIFICATION_DATA_TOKEN is required");
        this.token = token;
    }

    public JsonNode get(UUID id, String path) {
        return request("GET", "/devices/" + id + path, null, id, false);
    }

    public JsonNode put(UUID id, String path, Object body) {
        return request("PUT", "/devices/" + id + path, body, id, false);
    }

    public JsonNode read(String path) {
        return request("GET", path, null, null, false);
    }

    public JsonNode find(String path) {
        return request("GET", path, null, null, true);
    }

    public JsonNode write(String method, String path, Object body) {
        return request(method, path, body, null, false);
    }

    private JsonNode request(String method, String path, Object body, UUID id, boolean optional) {
        try {
            var b =
                    HttpRequest.newBuilder(URI.create(base + "/internal/notifications" + path))
                            .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                            .header("Accept", "application/json")
                            .header("Authorization", "Bearer " + token);
            if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody());
            else
                b.header("Content-Type", "application/json")
                        .method(
                                method,
                                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var r = send(b.build());
            if (r.statusCode() == 400)
                throw new ValidationException(path.equals("/settings") || path.startsWith("/settings?")
                        ? settingsErrors(r.body())
                        : Map.of("core", "Core отклонил запрос"));
            if (r.statusCode() == 404 && optional) return null;
            if (r.statusCode() == 404 && id != null) throw new NotFoundException(id);
            if (r.statusCode() < 200 || r.statusCode() >= 300)
                throw new Failure(r.statusCode(), null);
            return r.body().isBlank() ? null : json.readTree(r.body());
        } catch (IOException e) {
            throw new Failure(0, e);
        }
    }

    private Map<String, String> settingsErrors(String body) throws IOException {
        if (!body.isBlank()) {
            JsonNode response = json.readTree(body);
            var errors = new LinkedHashMap<String, String>();
            for (String field : List.of("body", "norm", "deviation")) {
                JsonNode error = response.path(field);
                if (error.isTextual()) errors.put(field, error.textValue());
            }
            if (!errors.isEmpty()) return errors;
        }
        return Map.of("core", "Core отклонил запрос");
    }

    private HttpResponse<String> send(HttpRequest request) {
        if (Thread.currentThread().isInterrupted()) throw new Failure(0, new InterruptedException());
        var reply = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return reply.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            reply.cancel(true);
            Thread.currentThread().interrupt();
            throw new Failure(0, e);
        } catch (TimeoutException e) {
            reply.cancel(true);
            throw new Failure(0, e);
        } catch (ExecutionException e) {
            throw new Failure(0, e.getCause());
        }
    }
}