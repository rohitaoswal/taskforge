package com.taskforge.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.validation.ValidatedHttpTarget;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PinnedHttpClientTest {

    private static final int ONE_MIB = 1024 * 1024;

    @Test
    void blockingRequestWriteIsBoundedByTheOverallDeadline() throws Exception {
        try (RawServer server = new RawServer(socket -> { /* accept and never read */ })) {
            byte[] body = new byte[8 * ONE_MIB];
            Arrays.fill(body, (byte) 'a');
            ExecutorService executor =
                    Executors.newSingleThreadExecutor(
                            runnable -> {
                                Thread thread = new Thread(runnable, "pinned-client-write-test");
                                thread.setDaemon(true);
                                return thread;
                            });
            try {
                Future<JobExecutionException> future =
                        executor.submit(
                                () -> {
                                    try {
                                        PinnedHttpClient.send(
                                                target(server.port(), "/slow-read"),
                                                "POST",
                                                Map.of(),
                                                body,
                                                Duration.ofSeconds(1));
                                        return null;
                                    } catch (JobExecutionException exception) {
                                        return exception;
                                    }
                                });
                JobExecutionException exception = future.get(8, TimeUnit.SECONDS);

                assertNotNull(exception, "blocked write must fail with a timeout");
                assertTrue(exception.isRetryable());
                assertTrue(exception.getMessage().contains("timed out"), exception.getMessage());
            } finally {
                server.close();
                executor.shutdownNow();
            }
        }
    }

    @Test
    void successResponseWithoutContentLengthLargerThanOneMibFails() throws Exception {
        byte[] payload = new byte[ONE_MIB + 64];
        Arrays.fill(payload, (byte) 'x');
        try (RawServer server =
                new RawServer(
                        socket -> {
                            readRequestHead(socket.getInputStream());
                            OutputStream output = socket.getOutputStream();
                            output.write(
                                    ("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n")
                                            .getBytes(StandardCharsets.ISO_8859_1));
                            output.write(payload);
                            output.flush();
                        })) {
            JobExecutionException exception =
                    assertThrows(
                            JobExecutionException.class,
                            () ->
                                    PinnedHttpClient.send(
                                            target(server.port(), "/huge"),
                                            "GET",
                                            Map.of(),
                                            new byte[0],
                                            Duration.ofSeconds(10)));

            assertTrue(!exception.isRetryable());
            assertTrue(exception.getMessage().contains("1 MiB"), exception.getMessage());
        }
    }

    @Test
    void skipsInterimOneHundredRangeResponses() throws Exception {
        try (RawServer server =
                new RawServer(
                        socket -> {
                            readRequestHead(socket.getInputStream());
                            OutputStream output = socket.getOutputStream();
                            output.write(
                                    ("HTTP/1.1 103 Early Hints\r\n"
                                                    + "Link: </style.css>; rel=preload\r\n\r\n")
                                            .getBytes(StandardCharsets.ISO_8859_1));
                            output.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                                                    + "Connection: close\r\n\r\nok")
                                            .getBytes(StandardCharsets.ISO_8859_1));
                            output.flush();
                        })) {
            PinnedHttpClient.Response response =
                    PinnedHttpClient.send(
                            target(server.port(), "/interim"),
                            "GET",
                            Map.of(),
                            new byte[0],
                            Duration.ofSeconds(5));

            assertEquals(200, response.statusCode());
            assertEquals("ok", new String(response.body(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void sniHostNameStripsTrailingDots() {
        assertEquals("example.com", PinnedHttpClient.sniHostName("example.com.").getAsciiName());
        assertEquals("example.com", PinnedHttpClient.sniHostName("example.com").getAsciiName());
    }

    private static ValidatedHttpTarget target(int port, String path) {
        return new ValidatedHttpTarget(
                URI.create("http://127.0.0.1:" + port + path),
                List.of(InetAddress.getLoopbackAddress()));
    }

    private static void readRequestHead(InputStream input) throws IOException {
        int matched = 0;
        int value;
        while ((value = input.read()) >= 0) {
            matched =
                    switch (matched) {
                        case 0 -> value == '\r' ? 1 : 0;
                        case 1 -> value == '\n' ? 2 : (value == '\r' ? 1 : 0);
                        case 2 -> value == '\r' ? 3 : 0;
                        case 3 -> value == '\n' ? 4 : 0;
                        default -> matched;
                    };
            if (matched == 4) {
                return;
            }
        }
    }

    private static final class RawServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private volatile Socket accepted;
        private final Thread thread;

        RawServer(SocketHandler handler) throws IOException {
            serverSocket = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            thread =
                    new Thread(
                            () -> {
                                try {
                                    Socket socket = serverSocket.accept();
                                    accepted = socket;
                                    handler.handle(socket);
                                } catch (IOException ignored) {
                                    // The test closed the server or the client went away.
                                }
                            });
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        @Override
        public void close() {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Closing is best-effort in test cleanup.
            }
            Socket socket = accepted;
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // Closing is best-effort in test cleanup.
                }
            }
            thread.interrupt();
        }
    }

    @FunctionalInterface
    private interface SocketHandler {
        void handle(Socket socket) throws IOException;
    }
}
