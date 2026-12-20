package app.clearsms.data.backup;

import com.sun.net.httpserver.HttpServer;
import org.junit.Test;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public class DriveHttpTransportTest {
    @Test public void fileUploadSendsTheExactBytesInMultipart() throws Exception {
        byte[] data = "synthetic-zip-bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<byte[]> received = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/upload/files", exchange -> {
            received.set(exchange.getRequestBody().readAllBytes());
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        File file = File.createTempFile("drive-network", ".zip");
        try {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            DriveHttpTransport transport = new DriveHttpTransport(base, base + "/upload");
            assertEquals("{}", transport.uploadCandidate("test-token", file));
            String body = new String(received.get(), StandardCharsets.UTF_8);
            assertTrue(body.contains("clearsms-backup.zip"));
            assertTrue(body.contains("synthetic-zip-bytes"));
        } finally { server.stop(0); file.delete(); }
    }

    @Test public void streamedDownloadEnforcesSizeLimit() throws Exception {
        byte[] data = "0123456789".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/files/test", exchange -> {
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        try {
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            DriveHttpTransport transport = new DriveHttpTransport(base, base);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            transport.download("test-token", "test", data.length, out);
            assertArrayEquals(data, out.toByteArray());
            try { transport.download("test-token", "test", data.length - 1, new ByteArrayOutputStream()); fail("oversize accepted"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("large")); }
        } finally { server.stop(0); }
    }
}
