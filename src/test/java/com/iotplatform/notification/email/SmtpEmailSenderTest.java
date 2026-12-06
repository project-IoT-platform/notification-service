package com.iotplatform.notification.email;

import com.iotplatform.notification.config.Config;
import com.iotplatform.notification.exception.DeliveryException;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SmtpEmailSenderTest {
    @Test
    void deadlineClosesSocketWhileWaitingForFinalDataResponse() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5_000);
            FutureTask<Boolean> closedAfterData = new FutureTask<>(() -> {
                try (Socket peer = server.accept()) {
                    peer.setSoTimeout(5_000);
                    BufferedReader in = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream out = peer.getOutputStream();
                    reply(out, "220 test SMTP");
                    assertTrue(in.readLine().startsWith("EHLO "));
                    reply(out, "250 test");
                    assertTrue(in.readLine().startsWith("MAIL FROM:"));
                    reply(out, "250 accepted");
                    assertTrue(in.readLine().startsWith("RCPT TO:"));
                    reply(out, "250 accepted");
                    assertEquals("DATA", in.readLine());
                    reply(out, "354 write message");
                    String line;
                    do {
                        line = in.readLine();
                        assertNotNull(line);
                    } while (!line.equals("."));
                    // Окончательный статус письма неизвестен, пока сервер не ответил.
                    return in.readLine() == null;
                }
            });
            Thread.ofVirtual().start(closedAfterData);
            SmtpEmailSender sender = new SmtpEmailSender(Config.fromMap(Map.of(
                    "SMTP_HOST", "127.0.0.1", "SMTP_PORT", String.valueOf(server.getLocalPort()),
                    "SMTP_SECURITY", "NONE", "SMTP_FROM", "sender@example.test", "SMTP_TIMEOUT_MS", "10000")));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            DeliveryException failure = assertThrows(DeliveryException.class,
                    () -> sender.send("recipient@example.test", "subject", null, "body", deadline));

            assertEquals(DeliveryException.Kind.UNCERTAIN, failure.kind());
            assertTrue(closedAfterData.get(1, TimeUnit.SECONDS), "SMTP socket must be closed at the deadline");
            assertTrue(System.nanoTime() - deadline < TimeUnit.SECONDS.toNanos(1));
        }
    }

    private static void reply(OutputStream out, String response) throws Exception {
        out.write((response + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
