package com.iotplatform.notification.client;

import com.fasterxml.jackson.databind.*;
import com.iotplatform.notification.exception.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

public final class CoreClient {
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
                            .timeout(Duration.ofSeconds(10))
                            .header("Accept", "application/json")
                            .header("Authorization", "Bearer " + token);
            if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody());
            else
                b.header("Content-Type", "application/json")
                        .method(
                                method,
                                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 400)
                throw new ValidationException(Map.of("core", "Core отклонил запрос"));
            if (r.statusCode() == 404 && optional) return null;
            if (r.statusCode() == 404 && id != null) throw new NotFoundException(id);
            if (r.statusCode() < 200 || r.statusCode() >= 300)
                throw new IllegalStateException("Core HTTP " + r.statusCode());
            return r.body().isBlank() ? null : json.readTree(r.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Core request interrupted", e);
        } catch (IOException e) {
            throw new IllegalStateException("Core request failed", e);
        }
    }
}