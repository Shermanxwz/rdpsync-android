package com.rdp.sync;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Read only the fixed, length-delimited JSON from the disposable desktop. */
final class FixtureDesktopState {
    private static final byte[] GET = "GET /state HTTP/1.0\r\nHost: localhost\r\n\r\n"
            .getBytes(StandardCharsets.US_ASCII);

    private FixtureDesktopState() {}

    static String read(Runnable onReread) throws IOException {
        return read(new InetSocketAddress("10.0.2.2", 8765), 2000, onReread);
    }

    static String read(InetSocketAddress peer, int timeoutMs, Runnable onReread) throws IOException {
        // Share the original connect + read budget. Only a timed-out read of
        // this idempotent GET permits one new socket. Never replay input.
        long budget = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        long deadline = System.nanoTime() + 2 * budget;
        for (int attempt = 0; ; attempt++) {
            try (Socket socket = new Socket()) {
                socket.connect(peer, Math.min(timeoutMs, remaining(deadline)));
                socket.getOutputStream().write(GET);
                try {
                    return response(socket, Math.min(deadline, System.nanoTime() + budget));
                } catch (SocketTimeoutException timeout) {
                    if (attempt != 0 || System.nanoTime() >= deadline) throw timeout;
                }
            }
            onReread.run();
        }
    }

    private static int remaining(long deadline) throws SocketTimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new SocketTimeoutException("Desktop state deadline exhausted");
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(nanos));
    }

    private static int receive(Socket socket, long deadline, byte[] bytes, int offset) throws IOException {
        socket.setSoTimeout(remaining(deadline));
        int count = socket.getInputStream().read(bytes, offset, bytes.length - offset);
        if (count < 0) throw new EOFException("Truncated desktop state response");
        return offset + count;
    }

    private static String response(Socket socket, long deadline) throws IOException {
        // rdp_desktop.py sets Content-Length in bytes. Do not wait for EOF
        // after a complete body or count a multibyte character as one byte.
        byte[] header = new byte[4096];
        int used = 0;
        while (used < header.length) {
            used = receive(socket, deadline, header, used);
            String prefix = new String(header, 0, used, StandardCharsets.ISO_8859_1);
            int split = prefix.indexOf("\r\n\r\n");
            if (split < 0) continue;
            String[] lines = prefix.substring(0, split).split("\r\n");
            if (!lines[0].equals("HTTP/1.0 200 OK")) throw new IOException("Unexpected desktop state status");
            int length = -1;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 1) throw new IOException("Malformed desktop state header");
                String key = lines[i].substring(0, colon).trim();
                if (key.equalsIgnoreCase("Transfer-Encoding")) throw new IOException("Unexpected transfer encoding");
                if (!key.equalsIgnoreCase("Content-Length")) continue;
                String value = lines[i].substring(colon + 1).trim();
                if (length != -1 || !value.matches("[0-9]{1,6}")) throw new IOException("Invalid desktop state length");
                length = Integer.parseInt(value);
            }
            int received = used - (split + 4);
            if (length <= 0 || length > 256 * 1024 || received > length) throw new IOException("Invalid desktop state size");
            byte[] body = new byte[length];
            System.arraycopy(header, split + 4, body, 0, received);
            while (received < length) received = receive(socket, deadline, body, received);
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
        }
        throw new IOException("Oversized desktop state headers");
    }
}
