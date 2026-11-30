package com.iotplatform.notification.data;

import com.iotplatform.notification.api.ApiServer;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.client.CoreClient;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.fake.Fakes;
import com.iotplatform.notification.model.*;
import com.iotplatform.notification.service.NotificationService;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class HttpCoreDataTest {
    @Test void readsProtectedCoreUserAndDeviceApi() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var id = UUID.randomUUID();
        var missing = UUID.randomUUID();
        var auth = new AtomicReference<String>();
        server.createContext("/internal/notifications/", ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String path = ex.getRequestURI().getPath();
            String response;
            if (path.equals("/internal/notifications/users/" + id)) {
                response = "{\"id\":\"" + id + "\",\"username\":\"test\",\"email\":\"test@example.org\",\"role\":\"ADMIN\"}";
            } else if (path.equals("/internal/notifications/devices/" + id)) {
                response = "{\"deviceId\":\"" + id + "\",\"userId\":null,\"name\":\"sensor\",\"manufacturer\":null,\"batteryLevel\":null,\"state\":\"OFF\",\"geolocation\":null,\"lastDataTime\":\"2026-01-01T00:00:00Z\"}";
            } else {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, bytes.length);
            try (var out = ex.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try {
            var data = new HttpCoreData(new CoreClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-token"));
            assertTrue(data.findUser(id).orElseThrow().admin());
            var device = data.findDevice(id).orElseThrow();
            assertEquals(id, device.id());
            assertFalse(device.on());
            assertNull(device.userId());
            assertEquals(java.time.Instant.parse("2026-01-01T00:00:00Z"), device.lastDataTime());
            assertTrue(data.findUser(missing).isEmpty());
            assertTrue(data.findDevice(missing).isEmpty());
            assertEquals("Bearer test-token", auth.get());
        } finally { server.stop(0); }
    }

    @Test void limitsAndNormUseCoreContract() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = new AtomicReference<String>();
        var path = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        server.createContext("/", ex -> {
            path.set(ex.getRequestURI().getPath());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"batteryLimit\":20,\"telemetryLimits\":[]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, response.length);
            try (var out = ex.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            var core = new CoreClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-token");
            var limits = new HttpCoreData(core);
            var id = UUID.randomUUID();
            assertEquals(20, limits.getLimits(id).batteryLimit());
            assertEquals("Bearer test-token", auth.get());
            limits.replaceLimits(id, 25, null);
            var mapper = new ObjectMapper();
            assertFalse(mapper.readTree(body.get()).has("telemetryLimits"));
            limits.replaceLimits(id, null, List.of());
            assertTrue(mapper.readTree(body.get()).get("batteryLimit").isNull());
            assertTrue(mapper.readTree(body.get()).get("telemetryLimits").isArray());
            assertEquals(NormRules.Result.SAVED, new HttpCoreData(core).setNorm(id, (short) 1, NormOperator.GE, 25));
            assertTrue(path.get().endsWith("/norms/1/GE"));
            assertEquals(25.0, mapper.readTree(body.get()).get("value").doubleValue());
        } finally { server.stop(0); }
    }

    @Test void settingsValidationErrorsAreReturnedByCore() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = new AtomicReference<String>();
        server.createContext("/internal/notifications/settings", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"deviation\":\"должно быть числом не меньше 0\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(400, response.length);
            try (var out = ex.getResponseBody()) { out.write(response); }
        });
        server.start();
        try {
            var data = new HttpCoreData(new CoreClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-token"));
            var failure = assertThrows(ValidationException.class, () -> data.saveDefaults(null, -1.0));
            assertEquals(Map.of("deviation", "должно быть числом не меньше 0"), failure.getErrors());
            var json = new ObjectMapper().readTree(body.get());
            assertFalse(json.hasNonNull("norm"));
            assertEquals(-1.0, json.required("deviation").asDouble());
        } finally {
            server.stop(0);
        }
    }

    @Test void publicSettingsFacadeSendsOnlyChangedFieldsAndPreservesCoreValidation() throws Exception {
        var core = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var mapper = new ObjectMapper();
        core.createContext("/internal/notifications/settings", ex -> {
            try (ex) {
                var method = ex.getRequestMethod();
                requests.add(method);
                if (method.equals("PUT")) {
                    requests.add(ex.getRequestURI().getRawQuery());
                    var patch = mapper.readTree(ex.getRequestBody());
                    requests.add(patch.has("norm") ? "norm" : "deviation");
                    if (patch.has("norm") && patch.path("norm").isNumber()
                            && !Double.isFinite(patch.path("norm").asDouble())) {
                        byte[] error = "{\"norm\":\"должно быть числом\"}".getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(400, error.length);
                        ex.getResponseBody().write(error);
                    } else {
                        byte[] saved = "{\"norm\":25.0,\"deviation\":8.5}".getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(200, saved.length);
                        ex.getResponseBody().write(saved);
                    }
                } else {
                    byte[] settings = "{\"norm\":99.0,\"deviation\":8.5}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, settings.length);
                    ex.getResponseBody().write(settings);
                }
            }
        });
        var coreData = new HttpCoreData(new CoreClient("http://127.0.0.1:" + core.getAddress().getPort(), "test-token"));
        var world = new Fakes.World();
        var service = new NotificationService(world.platform, coreData, world.limits, world.norms,
                new Dispatcher(List.of(world.channel), Runnable::run, world.deliveries), world.deliveries);
        var api = new ApiServer(0, service);
        core.start();
        api.start();
        try (var http = HttpClient.newHttpClient()) {
            var settings = URI.create("http://127.0.0.1:" + api.port() + "/settings");
            var patch = HttpRequest.newBuilder(settings)
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"deviation\":8.5}")).build();
            var updated = http.send(patch, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, updated.statusCode());
            assertEquals(mapper.readTree("{\"norm\":25.0,\"deviation\":8.5}"), mapper.readTree(updated.body()));
            assertEquals(List.of("PUT", "return=representation", "deviation"), requests);

            var overflow = HttpRequest.newBuilder(settings)
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"norm\":1e999}")).build();
            var rejected = http.send(overflow, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, rejected.statusCode());
            assertEquals("должно быть числом", mapper.readTree(rejected.body()).required("norm").asText());
            assertEquals(List.of("PUT", "return=representation", "deviation", "PUT", "return=representation", "norm"), requests);

            var string = HttpRequest.newBuilder(settings)
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"norm\":\"25\"}")).build();
            var stringResult = http.send(string, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, stringResult.statusCode());
            assertEquals("должно быть числом", mapper.readTree(stringResult.body()).required("norm").asText());
            assertEquals(List.of("PUT", "return=representation", "deviation", "PUT", "return=representation", "norm"), requests);
        } finally {
            api.stop();
            core.stop(0);
        }
    }
}
