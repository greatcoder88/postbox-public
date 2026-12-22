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
        DriveBackupArchive.verify(new ByteArrayInputStream(out.toByteArray()));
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
        catch (DriveBackupArchive.InvalidArchiveException expected) { assertTrue(expected.getMessage().contains("checksum")); }
        try { DriveBackupArchive.verify(new ByteArrayInputStream(changed.toByteArray())); fail("stream verifier accepted tampered payload"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("checksum")); }
    }
    @Test public void incompleteExportIsRejected() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        zip.putNextEntry(new ZipEntry("messages.json"));
        zip.write("{}".getBytes(StandardCharsets.UTF_8));
        zip.closeEntry(); zip.finish();
        try { DriveBackupArchive.read(new ByteArrayInputStream(out.toByteArray())); fail("incomplete archive accepted"); }
        catch (DriveBackupArchive.InvalidArchiveException expected) { assertTrue(expected.getMessage().contains("Incomplete")); }
    }
    @Test public void streamedFilesRemainCompatibleWithExistingReader() throws Exception {
        File messages = File.createTempFile("drive-messages", ".json");
        File settings = File.createTempFile("drive-settings", ".json");
        try {
            byte[] m = "{\"messages\":[1,2]}".getBytes(StandardCharsets.UTF_8);
            byte[] s = "{\"settings\":{}}".getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = new FileOutputStream(messages)) { out.write(m); }
            try (OutputStream out = new FileOutputStream(settings)) { out.write(s); }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DriveBackupArchive.write(out, messages, settings);
            DriveBackupArchive.verify(new ByteArrayInputStream(out.toByteArray()));
            DriveBackupArchive.Contents contents = DriveBackupArchive.read(new ByteArrayInputStream(out.toByteArray()));
            assertArrayEquals(m, contents.messages);
            assertArrayEquals(s, contents.settings);
        } finally { messages.delete(); settings.delete(); }
    }
}
