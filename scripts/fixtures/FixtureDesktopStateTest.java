package com.rdp.sync;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Host loopback regression for the actual Android test helper. No emulator required. */
public final class FixtureDesktopStateTest {
    private static final String OK = "HTTP/1.0 200 OK\r\n";
    private static final String BODY = "{\"text\":\"输入法\"}";
    private static final String COMPLETE = OK + "Content-Length: " + BODY.getBytes(UTF_8).length + "\r\n\r\n" + BODY;

    private static void serve(ServerSocket server, String reply) throws IOException {
        try (Socket client = server.accept()) {
            client.setSoTimeout(5000);
            byte[] expected = "GET /state HTTP/1.0\r\nHost: localhost\r\n\r\n".getBytes(UTF_8);
            if (!java.util.Arrays.equals(client.getInputStream().readNBytes(expected.length), expected))
                throw new AssertionError("Unexpected desktop request");
            if (reply != null) {
                byte[] bytes = reply.getBytes(UTF_8);
                int split = Math.min(31, bytes.length);
                client.getOutputStream().write(bytes, 0, split);
                client.getOutputStream().write(bytes, split, bytes.length - split);
            }
            // Keep a complete response open, or stall the first request until
            // the client times out. A truncated response gets an immediate EOF.
            if ((reply == null || COMPLETE.equals(reply)) && client.getInputStream().read() != -1)
                throw new AssertionError("Unexpected second request on socket");
        }
    }

    private static void check(boolean success, String... replies) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            FutureTask<Void> peer = new FutureTask<>(() -> {
                for (String reply : replies) serve(server, reply);
                return null;
            });
            new Thread(peer).start();
            int[] rereads = {0};
            try {
                String result = FixtureDesktopState.read((InetSocketAddress) server.getLocalSocketAddress(),
                        500, 500, 65536, () -> rereads[0]++);
                if (!success || !BODY.equals(result)) throw new AssertionError("Invalid desktop state accepted");
            } catch (IOException error) {
                if (success || (error instanceof SocketTimeoutException) != (replies.length == 2)) throw error;
            }
            peer.get(5, TimeUnit.SECONDS);
            if (rereads[0] != replies.length - 1) throw new AssertionError("Unexpected reread count");
        }
    }

    public static void main(String[] args) throws Exception {
        check(true, COMPLETE);
        check(true, null, COMPLETE);
        check(false, null, null);
        check(false, COMPLETE.replace("200 OK", "503 Unavailable"));
        check(false, OK + "\r\n{}");
        check(false, OK + "Content-Length: 2\r\nContent-Length: 2\r\n\r\n{}");
        check(false, OK + "Transfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n{}");
        check(false, OK + "Content-Length: 999999\r\n\r\n{}");
        check(false, OK + "Content-Length: 65536\r\n\r\n{}");
        check(false, OK + "Content-Length: 10\r\n\r\n{}");
        System.out.println("Desktop state loopback: 10 checks passed");
    }
}
