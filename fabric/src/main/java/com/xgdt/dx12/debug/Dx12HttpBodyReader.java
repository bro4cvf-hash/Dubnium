package com.xgdt.dx12.debug;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP/1.1 header and body reader supporting {@code Content-Length} and chunked transfer encoding.
 */
final class Dx12HttpBodyReader {
    static final int MAX_HEADER_BYTES = 8192;
    static final int MAX_BODY_BYTES = 1_048_576;

    private Dx12HttpBodyReader() {}

    static final class HttpParseException extends IOException {
        final int status;
        final String reason;
        final String errorCode;

        HttpParseException(int status, String reason, String errorCode) {
            super(errorCode);
            this.status = status;
            this.reason = reason;
            this.errorCode = errorCode;
        }
    }

    static String readHeaderBlock(BufferedInputStream in) throws IOException {
        byte[] buf = new byte[MAX_HEADER_BYTES];
        int len = 0;
        while (len < buf.length) {
            int b = in.read();
            if (b < 0) {
                break;
            }
            buf[len++] = (byte) b;
            if (len >= 4
                    && buf[len - 4] == '\r' && buf[len - 3] == '\n'
                    && buf[len - 2] == '\r' && buf[len - 1] == '\n') {
                return new String(buf, 0, len - 4, StandardCharsets.ISO_8859_1);
            }
            if (len >= 2 && buf[len - 2] == '\n' && buf[len - 1] == '\n') {
                return new String(buf, 0, len - 2, StandardCharsets.ISO_8859_1);
            }
        }
        if (len == buf.length) {
            throw new HttpParseException(431, "Request Header Fields Too Large", "headers_too_large");
        }
        return len > 0 ? new String(buf, 0, len, StandardCharsets.ISO_8859_1) : null;
    }

    static String readBody(BufferedInputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            return readChunkedBody(in);
        }
        String contentLengthRaw = headers.get("content-length");
        if (contentLengthRaw == null || contentLengthRaw.isBlank()) {
            return "";
        }
        int contentLength;
        try {
            contentLength = Integer.parseInt(contentLengthRaw.trim());
        } catch (NumberFormatException e) {
            throw new HttpParseException(400, "Bad Request", "invalid_content_length");
        }
        if (contentLength < 0) {
            throw new HttpParseException(400, "Bad Request", "invalid_content_length");
        }
        if (contentLength > MAX_BODY_BYTES) {
            throw new HttpParseException(413, "Payload Too Large", "payload_too_large");
        }
        if (contentLength == 0) {
            return "";
        }
        return new String(readExactBytes(in, contentLength), StandardCharsets.UTF_8);
    }

    private static String readChunkedBody(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readCrLfLine(in);
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                throw new HttpParseException(400, "Bad Request", "invalid_chunk_size");
            }
            if (chunkSize < 0) {
                throw new HttpParseException(400, "Bad Request", "invalid_chunk_size");
            }
            if (chunkSize == 0) {
                while (!readCrLfLine(in).isEmpty()) {
                    // Skip trailing chunk headers
                }
                break;
            }
            if (chunkSize > MAX_BODY_BYTES - out.size()) {
                throw new HttpParseException(413, "Payload Too Large", "payload_too_large");
            }
            out.write(readExactBytes(in, chunkSize));
            String trailing = readCrLfLine(in);
            if (!trailing.isEmpty()) {
                throw new HttpParseException(400, "Bad Request", "malformed_chunk");
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static byte[] readExactBytes(BufferedInputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buf, offset, length - offset);
            if (read < 0) {
                throw new EOFException("Unexpected EOF while reading HTTP body");
            }
            offset += read;
        }
        return buf;
    }

    private static String readCrLfLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(64);
        while (line.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Unexpected EOF in chunked stream");
            }
            if (b == '\n') {
                byte[] raw = line.toByteArray();
                int len = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
                return new String(raw, 0, len, StandardCharsets.ISO_8859_1);
            }
            line.write(b);
        }
        throw new HttpParseException(400, "Bad Request", "chunk_line_too_long");
    }
}
