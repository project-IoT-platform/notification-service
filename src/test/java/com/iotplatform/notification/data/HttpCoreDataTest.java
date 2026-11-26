package com.iotplatform.notification.data;

import com.iotplatform.notification.client.CoreClient;
import com.iotplatform.notification.model.*;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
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
}