package app.clearsms.data.backup;

import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class DriveHttpTransportTest {
    @Test public void fileUploadSendsTheExactBytesInMultipart() throws Exception {
        byte[] data = "synthetic-zip-bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<byte[]> received = new AtomicReference<>();
        AtomicReference<String> requestLine = new AtomicReference<>();
        File file = File.createTempFile("drive-network", ".zip");
        try (LoopbackServer server = new LoopbackServer((line, body) -> {
            requestLine.set(line);
            received.set(body);
            return "{}".getBytes(StandardCharsets.UTF_8);
        })) {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
            String base = "http://127.0.0.1:" + server.port();
            DriveHttpTransport transport = new DriveHttpTransport(base, base + "/upload");
            assertEquals("{}", transport.uploadCandidate("test-token", file));
            assertTrue(requestLine.get().startsWith("POST /upload/files"));
            assertNotNull(received.get());
            String body = new String(received.get(), StandardCharsets.UTF_8);
            assertTrue(body.contains("clearsms-backup.zip"));
            assertTrue(body.contains("synthetic-zip-bytes"));
        } finally { file.delete(); }
    }

    @Test public void smallUploadReportsZeroThenTotalInOrder() throws Exception {
        byte[] data = "small-backup".getBytes(StandardCharsets.UTF_8);
        List<long[]> events = new ArrayList<>();
        File file = File.createTempFile("drive-small", ".zip");
        try (LoopbackServer server = new LoopbackServer((line, body) -> "{}".getBytes(StandardCharsets.UTF_8))) {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
            String base = "http://127.0.0.1:" + server.port();
            DriveHttpTransport transport = new DriveHttpTransport(base, base + "/upload");
            transport.uploadCandidate("test-token", file, (transferred, total) -> events.add(new long[]{transferred, total}));
            assertEquals(2, events.size());
            assertArrayEquals(new long[]{0L, data.length}, events.get(0));
            assertArrayEquals(new long[]{data.length, data.length}, events.get(1));
        } finally { file.delete(); }
    }

    @Test public void largeUploadReportsMonotonicProgressEndingAtTotal() throws Exception {
        byte[] data = new byte[200 * 1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i & 0xff);
        List<long[]> events = new ArrayList<>();
        File file = File.createTempFile("drive-large", ".zip");
        try (LoopbackServer server = new LoopbackServer((line, body) -> "{}".getBytes(StandardCharsets.UTF_8))) {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
            String base = "http://127.0.0.1:" + server.port();
            DriveHttpTransport transport = new DriveHttpTransport(base, base + "/upload");
            transport.uploadCandidate("test-token", file, (transferred, total) -> events.add(new long[]{transferred, total}));
            assertTrue("Expected intermediate progress updates", events.size() >= 4);
            assertArrayEquals(new long[]{0L, data.length}, events.get(0));
            long prev = -1L;
            for (long[] event : events) {
                assertEquals(data.length, event[1]);
                assertTrue("Progress went backwards: " + prev + " -> " + event[0], event[0] >= prev);
                prev = event[0];
            }
            assertArrayEquals(new long[]{data.length, data.length}, events.get(events.size() - 1));
        } finally { file.delete(); }
    }

    @Test public void failedUploadReportsHttpErrorAfterStreaming() throws Exception {
        byte[] data = "will-fail-backup".getBytes(StandardCharsets.UTF_8);
        List<long[]> events = new ArrayList<>();
        File file = File.createTempFile("drive-fail", ".zip");
        try (LoopbackServer server = new LoopbackServer((line, body) -> "server error".getBytes(StandardCharsets.UTF_8), 500)) {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
            String base = "http://127.0.0.1:" + server.port();
            DriveHttpTransport transport = new DriveHttpTransport(base, base + "/upload");
            try {
                transport.uploadCandidate("test-token", file, (transferred, total) -> events.add(new long[]{transferred, total}));
                fail("Expected HTTP 500 exception");
            } catch (DriveHttpTransport.DriveHttpException expected) {
                assertEquals(500, expected.status);
            }
            assertEquals(2, events.size());
            assertArrayEquals(new long[]{0L, data.length}, events.get(0));
            assertArrayEquals(new long[]{data.length, data.length}, events.get(1));
        } finally { file.delete(); }
    }

    @Test public void streamedDownloadEnforcesSizeLimit() throws Exception {
        byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
        try (LoopbackServer server = new LoopbackServer((line, body) -> {
            if (line.startsWith("GET /files/test")) return data;
            throw new IllegalStateException("Unexpected request: " + line);
        })) {
            String base = "http://127.0.0.1:" + server.port();
            DriveHttpTransport transport = new DriveHttpTransport(base, base);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            transport.download("test-token", "test", data.length, out);
            assertArrayEquals(data, out.toByteArray());
            try {
                transport.download("test-token", "test", data.length - 1, new ByteArrayOutputStream());
                fail("oversize accepted");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("large"));
            }
        }
    }

    private interface Handler {
        byte[] handle(String requestLine, byte[] body);
    }

    private static final class LoopbackServer implements Closeable {
        private final ServerSocket socket;
        private final Thread thread;

        LoopbackServer(Handler handler) throws IOException {
            this(handler, 200);
        }

        LoopbackServer(Handler handler, int statusCode) throws IOException {
            socket = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        client.setSoTimeout(5000);
                        handleClient(client, handler, statusCode);
                    } catch (IOException ignored) {
                        if (socket.isClosed()) return;
                    }
                }
            }, "drive-http-transport-test");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return socket.getLocalPort(); }

        private static void handleClient(Socket client, Handler handler, int statusCode) throws IOException {
            InputStream in = client.getInputStream();
            String headers = readHeaders(in);
            if (headers.isEmpty()) return;
            String[] lines = headers.split("\r\n");
            String requestLine = lines[0];
            int contentLength = 0;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                    if ("content-length".equals(name)) {
                        contentLength = Integer.parseInt(lines[i].substring(colon + 1).trim());
                    }
                }
            }
            byte[] body = readExactly(in, contentLength);
            byte[] response = handler.handle(requestLine, body);
            OutputStream out = client.getOutputStream();
            String reason = statusCode == 200 ? "OK" : "Internal Server Error";
            String head = "HTTP/1.1 " + statusCode + " " + reason + "\r\nContent-Length: " + response.length + "\r\nConnection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(response);
            out.flush();
        }

        private static String readHeaders(InputStream in) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int state = 0;
            int b;
            while ((b = in.read()) != -1) {
                out.write(b);
                if (b == '\r' && (state == 0 || state == 2)) state++;
                else if (b == '\n' && (state == 1 || state == 3)) state++;
                else state = (b == '\r') ? 1 : 0;
                if (state == 4) break;
            }
            return out.toString("US-ASCII");
        }

        private static byte[] readExactly(InputStream in, int length) throws IOException {
            if (length <= 0) return new byte[0];
            ByteArrayOutputStream out = new ByteArrayOutputStream(length);
            byte[] buffer = new byte[Math.min(length, 8192)];
            int remaining = length;
            while (remaining > 0) {
                int n = in.read(buffer, 0, Math.min(remaining, buffer.length));
                if (n == -1) throw new IOException("Unexpected end of request body");
                out.write(buffer, 0, n);
                remaining -= n;
            }
            return out.toByteArray();
        }

        @Override public void close() throws IOException {
            socket.close();
        }
    }
}
