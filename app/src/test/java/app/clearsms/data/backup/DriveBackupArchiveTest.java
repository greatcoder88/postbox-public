package app.clearsms.data.backup;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;

public class DriveBackupArchiveTest {
    @Test public void roundTripKeepsBothExports() throws Exception {
        byte[] messages = "{\"messages\":[]}".getBytes(StandardCharsets.UTF_8);
        byte[] settings = "{\"settings\":{}}".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DriveBackupArchive.write(out, messages, settings);
        DriveBackupArchive.Contents read = DriveBackupArchive.read(new ByteArrayInputStream(out.toByteArray()));
        assertArrayEquals(messages, read.messages);
        assertArrayEquals(settings, read.settings);
    }
    @Test public void alteredPayloadIsRejectedEvenWhenZipIsReadable() throws Exception {
        ByteArrayOutputStream original = new ByteArrayOutputStream();
        DriveBackupArchive.write(original, "{\"messages\":[1]}".getBytes(StandardCharsets.UTF_8), "{\"theme\":\"dark\"}".getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream changed = new ByteArrayOutputStream();
        ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(original.toByteArray()));
        ZipOutputStream out = new ZipOutputStream(changed);
        ZipEntry entry;
        while ((entry = in.getNextEntry()) != null) {
            byte[] bytes = in.readAllBytes();
            out.putNextEntry(new ZipEntry(entry.getName()));
            out.write(entry.getName().equals("messages.json") ? "{\"messages\":[2]}".getBytes(StandardCharsets.UTF_8) : bytes);
            out.closeEntry();
            in.closeEntry();
        }
        out.finish();
        try { DriveBackupArchive.read(new ByteArrayInputStream(changed.toByteArray())); fail("tampered payload accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("checksum")); }
    }
    @Test public void incompleteExportIsRejected() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        zip.putNextEntry(new ZipEntry("messages.json"));
        zip.write("{}".getBytes(StandardCharsets.UTF_8));
        zip.closeEntry(); zip.finish();
        try { DriveBackupArchive.read(new ByteArrayInputStream(out.toByteArray())); fail("incomplete archive accepted"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("Incomplete")); }
    }
}
