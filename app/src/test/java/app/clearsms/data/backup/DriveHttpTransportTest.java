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
            socket = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        client.setSoTimeout(5000);
                        handleClient(client, handler);
                    } catch (IOException ignored) {
                        if (socket.isClosed()) return;
                    }
                }
            }, "drive-http-transport-test");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return socket.getLocalPort(); }

        private static void handleClient(Socket client, Handler handler) throws IOException {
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
            String head = "HTTP/1.1 200 OK\r\nContent-Length: " + response.length + "\r\nConnection: close\r\n\r\n";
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
