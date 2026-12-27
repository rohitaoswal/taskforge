package com.taskforge.worker.handler;

import com.taskforge.core.execution.JobExecutionException;
import com.taskforge.core.validation.ValidatedHttpTarget;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class PinnedHttpClient {

    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_FAILURE_BODY_BYTES = 1024;
    private static final int MAX_LINE_BYTES = 16 * 1024;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_INTERIM_RESPONSES = 8;
    private static final ScheduledExecutorService DEADLINE_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(
                    runnable -> {
                        Thread thread = new Thread(runnable, "taskforge-http-deadline");
                        thread.setDaemon(true);
                        return thread;
                    });
    private static final Set<String> RESERVED_HEADERS =
            Set.of(
                    "connection",
                    "content-length",
                    "expect",
                    "host",
                    "keep-alive",
                    "proxy-connection",
                    "te",
                    "trailer",
                    "transfer-encoding",
                    "upgrade");

    private PinnedHttpClient() {
    }

    static Response send(
            ValidatedHttpTarget target,
            String method,
            Map<String, String> headers,
            byte[] requestBody,
            Duration timeout)
            throws JobExecutionException {
        URI uri = target.uri();
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        int port = uri.getPort();
        if (port < 0) {
            port = https ? 443 : 80;
        }
        long deadline = deadlineNanos(timeout);
        IOException lastFailure = null;
        for (InetAddress address : target.addresses()) {
            int remainingMillis = remainingMillis(deadline);
            if (remainingMillis <= 0) {
                throw timeout(timeout);
            }
            Socket socket = new Socket();
            AtomicBoolean timedOut = new AtomicBoolean(false);
            ScheduledFuture<?> watchdog = scheduleClose(socket, deadline, timedOut);
            try {
                socket.connect(new InetSocketAddress(address, port), remainingMillis);
                Socket connected = https ? startTls(socket, uri, port, deadline) : socket;
                socket = connected;
                return exchange(
                        socket,
                        target,
                        method,
                        headers,
                        requestBody,
                        timeout,
                        deadline);
            } catch (SocketTimeoutException exception) {
                throw timeout(timeout);
            } catch (IOException exception) {
                if (timedOut.get() || remainingMillis(deadline) <= 0) {
                    throw timeout(timeout);
                }
                lastFailure = exception;
            } finally {
                watchdog.cancel(false);
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // The exchange result or failure is already known.
                }
            }
        }
        String detail =
                lastFailure == null
                        ? "connection failed"
                        : lastFailure.getClass().getSimpleName()
                                + (lastFailure.getMessage() == null
                                        ? ""
                                        : ": " + lastFailure.getMessage());
        throw new JobExecutionException("HTTP request failed: " + detail, lastFailure, true);
    }

    private static Socket startTls(Socket socket, URI uri, int port, long deadline)
            throws IOException {
        String host = tlsHost(uri.getHost());
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket tls = (SSLSocket) factory.createSocket(socket, host, port, true);
        SSLParameters parameters = tls.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        if (!isIpLiteral(host)) {
            parameters.setServerNames(List.of(sniHostName(uri.getHost())));
        }
        tls.setSSLParameters(parameters);
        int remaining = remainingMillis(deadline);
        if (remaining <= 0) {
            throw new SocketTimeoutException("TLS handshake timed out");
        }
        tls.setSoTimeout(remaining);
        tls.startHandshake();
        return tls;
    }

    private static Response exchange(
            Socket socket,
            ValidatedHttpTarget target,
            String method,
            Map<String, String> headers,
            byte[] requestBody,
            Duration timeout,
            long deadline)
            throws IOException, JobExecutionException {
        URI uri = target.uri();
        OutputStream output = socket.getOutputStream();
        writeRequest(output, uri, method, headers, requestBody == null ? new byte[0] : requestBody);
        output.flush();

        BufferedInputStream input = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
        int status;
        Map<String, String> responseHeaders;
        int interimCount = 0;
        while (true) {
            String statusLine = readLine(socket, input, deadline, MAX_LINE_BYTES);
            if (statusLine == null) {
                throw new IOException("server closed the connection without a response");
            }
            status = parseStatus(statusLine);
            responseHeaders = readHeaders(socket, input, deadline);
            if (status < 100 || status >= 200) {
                break;
            }
            if (status == 101) {
                throw JobExecutionException.nonRetryable(
                        "HTTP protocol upgrades are not supported");
            }
            if (++interimCount > MAX_INTERIM_RESPONSES) {
                throw new IOException("too many interim HTTP responses");
            }
        }
        if (status >= 300 && status < 400) {
            return new Response(status, new byte[0], responseHeaders);
        }
        int bodyLimit = status >= 200 && status < 300 ? MAX_RESPONSE_BYTES : MAX_FAILURE_BODY_BYTES;
        byte[] body = "HEAD".equals(method) || status == 204 || status == 304
                ? new byte[0]
                : readBody(socket, input, responseHeaders, bodyLimit, deadline);
        return new Response(status, body, responseHeaders);
    }

    private static void writeRequest(
            OutputStream output,
            URI uri,
            String method,
            Map<String, String> headers,
            byte[] body)
            throws IOException, JobExecutionException {
        StringBuilder head = new StringBuilder(512);
        head.append(method).append(' ').append(requestTarget(uri)).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(hostHeader(uri)).append("\r\n");
        head.append("Connection: close\r\n");
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            String value = header.getValue();
            if (name == null
                    || value == null
                    || name.isBlank()
                    || name.indexOf('\r') >= 0
                    || name.indexOf('\n') >= 0
                    || value.indexOf('\r') >= 0
                    || value.indexOf('\n') >= 0) {
                throw JobExecutionException.nonRetryable("HTTP request header is not valid");
            }
            if (RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            head.append(name).append(": ").append(value).append("\r\n");
        }
        if (body.length > 0 || methodCanHaveBody(method)) {
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        head.append("\r\n");
        output.write(head.toString().getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) {
            output.write(body);
        }
    }

    private static Map<String, String> readHeaders(
            Socket socket, InputStream input, long deadline) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        int totalBytes = 0;
        while (true) {
            String line = readLine(socket, input, deadline, MAX_LINE_BYTES);
            if (line == null) {
                throw new EOFException("unexpected end of response headers");
            }
            totalBytes += line.length() + 2;
            if (totalBytes > MAX_HEADER_BYTES) {
                throw new IOException("response headers exceed 64 KiB limit");
            }
            if (line.isEmpty()) {
                return headers;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IOException("malformed HTTP response header");
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            headers.merge(name, value, (existing, added) -> existing + ", " + added);
        }
    }

    private static byte[] readBody(
            Socket socket,
            InputStream input,
            Map<String, String> headers,
            int limit,
            long deadline)
            throws IOException, JobExecutionException {
        String transferEncoding = headers.getOrDefault("transfer-encoding", "");
        if (transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunkedBody(socket, input, limit, deadline);
        }
        String contentLength = headers.get("content-length");
        if (contentLength != null) {
            long declared;
            try {
                declared = Long.parseLong(contentLength.trim());
            } catch (NumberFormatException exception) {
                throw new IOException("invalid Content-Length", exception);
            }
            if (declared < 0) {
                throw new IOException("invalid Content-Length");
            }
            if (declared > limit) {
                if (limit < MAX_RESPONSE_BYTES) {
                    return readUpTo(socket, input, limit, deadline, false);
                }
                throw JobExecutionException.nonRetryable(
                        "HTTP response body exceeds 1 MiB limit");
            }
            return readExactly(socket, input, (int) declared, deadline);
        }
        return readUpTo(socket, input, limit, deadline, limit == MAX_RESPONSE_BYTES);
    }

    private static byte[] readChunkedBody(
            Socket socket, InputStream input, int limit, long deadline)
            throws IOException, JobExecutionException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(socket, input, deadline, 1024);
            if (sizeLine == null) {
                throw new EOFException("unexpected end of chunked response");
            }
            int extension = sizeLine.indexOf(';');
            String sizeText = (extension >= 0 ? sizeLine.substring(0, extension) : sizeLine).trim();
            long size;
            try {
                size = Long.parseLong(sizeText, 16);
            } catch (NumberFormatException exception) {
                throw new IOException("invalid chunk size", exception);
            }
            if (size < 0) {
                throw new IOException("invalid chunk size");
            }
            if (size == 0) {
                consumeTrailers(socket, input, deadline);
                return body.toByteArray();
            }
            if (size > limit - body.size()) {
                throw JobExecutionException.nonRetryable(
                        "HTTP response body exceeds 1 MiB limit");
            }
            body.write(readExactly(socket, input, (int) size, deadline));
            if (readByte(socket, input, deadline) != '\r'
                    || readByte(socket, input, deadline) != '\n') {
                throw new IOException("malformed chunk terminator");
            }
        }
    }

    private static void consumeTrailers(Socket socket, InputStream input, long deadline)
            throws IOException {
        for (int count = 0; count < 100; count++) {
            String line = readLine(socket, input, deadline, MAX_LINE_BYTES);
            if (line == null || line.isEmpty()) {
                return;
            }
        }
        throw new IOException("too many response trailers");
    }

    private static byte[] readUpTo(
            Socket socket,
            InputStream input,
            int limit,
            long deadline,
            boolean failIfExceeds)
            throws IOException, JobExecutionException {
        int target = failIfExceeds ? limit + 1 : limit;
        ByteArrayOutputStream body = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        while (body.size() < target) {
            int read =
                    readSome(
                            socket,
                            input,
                            buffer,
                            0,
                            Math.min(buffer.length, target - body.size()),
                            deadline);
            if (read < 0) {
                break;
            }
            body.write(buffer, 0, read);
            if (body.size() > limit) {
                throw JobExecutionException.nonRetryable(
                        "HTTP response body exceeds 1 MiB limit");
            }
        }
        return body.toByteArray();
    }

    private static byte[] readExactly(Socket socket, InputStream input, int length, long deadline)
            throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = readSome(socket, input, result, offset, length - offset, deadline);
            if (read < 0) {
                throw new EOFException("response body ended early");
            }
            offset += read;
        }
        return result;
    }

    private static String readLine(Socket socket, InputStream input, long deadline, int maxBytes)
            throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        while (true) {
            int value = readByte(socket, input, deadline);
            if (value < 0) {
                return line.size() == 0 ? null : line.toString(StandardCharsets.ISO_8859_1);
            }
            if (value == '\n') {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') {
                    length--;
                }
                return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
            }
            if (value == '\r') {
                continue;
            }
            if (line.size() >= maxBytes) {
                throw new IOException("HTTP response line exceeds limit");
            }
            line.write(value);
        }
    }

    private static int readByte(Socket socket, InputStream input, long deadline) throws IOException {
        int remaining = remainingMillis(deadline);
        if (remaining <= 0) {
            throw new SocketTimeoutException("response timed out");
        }
        socket.setSoTimeout(remaining);
        return input.read();
    }

    private static int readSome(
            Socket socket,
            InputStream input,
            byte[] buffer,
            int offset,
            int length,
            long deadline)
            throws IOException {
        int remaining = remainingMillis(deadline);
        if (remaining <= 0) {
            throw new SocketTimeoutException("response timed out");
        }
        socket.setSoTimeout(remaining);
        return input.read(buffer, offset, length);
    }

    private static int parseStatus(String statusLine) throws IOException {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2 || !"HTTP/1.1".equals(parts[0]) && !"HTTP/1.0".equals(parts[0])) {
            throw new IOException("malformed HTTP status line");
        }
        try {
            int status = Integer.parseInt(parts[1]);
            if (status < 100 || status > 599) {
                throw new IOException("HTTP status out of range");
            }
            return status;
        } catch (NumberFormatException exception) {
            throw new IOException("malformed HTTP status code", exception);
        }
    }

    private static String requestTarget(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

    private static String hostHeader(URI uri) {
        String host = uri.getHost();
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int port = uri.getPort();
        boolean defaultPort =
                port < 0
                        || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                        || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return defaultPort ? host : host + ":" + port;
    }

    private static boolean methodCanHaveBody(String method) {
        return "POST".equals(method)
                || "PUT".equals(method)
                || "PATCH".equals(method)
                || "OPTIONS".equals(method);
    }

    private static boolean isIpLiteral(String host) {
        return host != null && (host.indexOf(':') >= 0 || host.matches("\\d+(?:\\.\\d+){3}"));
    }

    static String tlsHost(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return end == host.length() ? host : host.substring(0, end);
    }

    static SNIHostName sniHostName(String rawHost) {
        return new SNIHostName(tlsHost(rawHost));
    }

    private static ScheduledFuture<?> scheduleClose(
            Socket socket, long deadline, AtomicBoolean timedOut) {
        return DEADLINE_WATCHDOG.schedule(
                () -> {
                    timedOut.set(true);
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                        // The request already finished or failed.
                    }
                },
                Math.max(1, remainingMillis(deadline)),
                TimeUnit.MILLISECONDS);
    }

    private static long deadlineNanos(Duration timeout) {
        long now = System.nanoTime();
        long duration = timeout.toNanos();
        long deadline = now + duration;
        return deadline < now ? Long.MAX_VALUE : deadline;
    }

    private static int remainingMillis(long deadline) {
        long remainingNanos = deadline - System.nanoTime();
        if (remainingNanos <= 0) {
            return 0;
        }
        long millis = (remainingNanos + 999_999L) / 1_000_000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1, millis));
    }

    private static JobExecutionException timeout(Duration timeout) {
        return new JobExecutionException(
                "HTTP request timed out after " + timeout.toSeconds() + "s", null, true);
    }

    record Response(int statusCode, byte[] body, Map<String, String> headers) {
    }
}
