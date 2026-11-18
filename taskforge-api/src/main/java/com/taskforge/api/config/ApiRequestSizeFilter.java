package com.taskforge.api.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Enumeration;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiRequestSizeFilter extends OncePerRequestFilter {

    private static final Set<String> METHODS_THAT_CAN_HAVE_BODIES =
            Set.of("POST", "PUT", "PATCH", "DELETE");

    private final ApiRequestLimitsProperties limits;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ApiRequestSizeFilter(
            ApiRequestLimitsProperties limits, ObjectMapper objectMapper, Clock clock) {
        this.limits = limits;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (headersExceedLimit(request)) {
            writeError(
                    response,
                    request,
                    HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE.value(),
                    "REQUEST_HEADERS_TOO_LARGE",
                    "Request headers exceed the configured size limit");
            return;
        }

        if (!canHaveBody(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (request.getContentLengthLong() > limits.maxBodyBytes()) {
            writeBodyTooLarge(response, request);
            return;
        }

        byte[] body = readAtMost(request.getInputStream(), limits.maxBodyBytes() + 1);
        if (body.length > limits.maxBodyBytes()) {
            writeBodyTooLarge(response, request);
            return;
        }
        filterChain.doFilter(new CachedBodyRequest(request, body), response);
    }

    private boolean headersExceedLimit(HttpServletRequest request) {
        Enumeration<String> names = request.getHeaderNames();
        if (names == null) {
            return false;
        }
        int count = 0;
        long totalBytes = 0;
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            Enumeration<String> values = request.getHeaders(name);
            if (values == null) {
                continue;
            }
            while (values.hasMoreElements()) {
                String value = values.nextElement();
                count++;
                if (count > limits.maxHeaderCount()) {
                    return true;
                }
                if (value != null && value.length() > limits.maxHeaderValueLength()) {
                    return true;
                }
                totalBytes += utf8Length(name) + utf8Length(value) + 4L;
                if (totalBytes > limits.maxHeaderBytes()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean canHaveBody(HttpServletRequest request) {
        return METHODS_THAT_CAN_HAVE_BODIES.contains(request.getMethod().toUpperCase())
                || request.getContentLengthLong() > 0
                || request.getHeader("Transfer-Encoding") != null;
    }

    private static byte[] readAtMost(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        int remaining = limit;
        while (remaining > 0) {
            int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read < 0) {
                break;
            }
            output.write(buffer, 0, read);
            remaining -= read;
        }
        return output.toByteArray();
    }

    private void writeBodyTooLarge(HttpServletResponse response, HttpServletRequest request)
            throws IOException {
        writeError(
                response,
                request,
                HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                "REQUEST_BODY_TOO_LARGE",
                "Request body exceeds the configured size limit");
    }

    private void writeError(
            HttpServletResponse response,
            HttpServletRequest request,
            int status,
            String code,
            String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(
                response.getOutputStream(),
                ApiErrorResponse.of(
                        Instant.now(clock), status, code, message, request.getRequestURI()));
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        private CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) {
                    return input.read(buffer, offset, length);
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("Async body reads are not supported");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset =
                    encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
