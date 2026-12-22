package app.clearsms.data.backup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Package two existing Clear SMS JSON exports; this class does not upload or restore them. */
public final class DriveBackupArchive {
    public static final class InvalidArchiveException extends IOException {
        InvalidArchiveException(String message) { super(message); }
        InvalidArchiveException(String message, Throwable cause) { super(message, cause); }
    }
    private static final String MESSAGES = "messages.json";
    private static final String SETTINGS = "settings.json";
    private static final String MANIFEST = "checksums.txt";
    private static final int MAX_ENTRY = 128 * 1024 * 1024;
    private static final String HEADER = "ClearSMS-Drive-Backup-v1\n";
    private DriveBackupArchive() {}

    /** Caller supplies completed JSON exports and retains control over stream lifetime. */
    public static void write(OutputStream out, byte[] messages, byte[] settings) throws IOException {
        validateInput(messages); validateInput(settings);
        String manifest = HEADER + hex(hash(messages)) + "  " + MESSAGES + "\n"
                + hex(hash(settings)) + "  " + SETTINGS + "\n";
        ZipOutputStream zip = new ZipOutputStream(out);
        add(zip, MESSAGES, messages); add(zip, SETTINGS, settings);
        add(zip, MANIFEST, manifest.getBytes(StandardCharsets.UTF_8));
        zip.finish(); zip.flush();
    }

    /** Stream completed JSON files without retaining a second copy in memory. */
    public static void write(OutputStream out, File messages, File settings) throws IOException {
        validateFile(messages); validateFile(settings);
        ZipOutputStream zip = new ZipOutputStream(out);
        String messagesHash = addFile(zip, MESSAGES, messages);
        String settingsHash = addFile(zip, SETTINGS, settings);
        String manifest = HEADER + messagesHash + "  " + MESSAGES + "\n"
                + settingsHash + "  " + SETTINGS + "\n";
        add(zip, MANIFEST, manifest.getBytes(StandardCharsets.UTF_8));
        zip.finish(); zip.flush();
    }

    /** Verify a package while retaining only the small manifest in memory. */
    public static void verify(InputStream input) throws IOException {
        ZipInputStream zip = new ZipInputStream(input);
        Set<String> names = new HashSet<>();
        Map<String, String> digests = new HashMap<>();
        byte[] manifest = null;
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            String name = entry.getName();
            if (entry.isDirectory() || !(MESSAGES.equals(name) || SETTINGS.equals(name) || MANIFEST.equals(name)) || !names.add(name)) {
                throw new IOException("Invalid or duplicate archive entry");
            }
            ByteArrayOutputStream small = MANIFEST.equals(name) ? new ByteArrayOutputStream() : null;
            MessageDigest digest = newDigest();
            byte[] buffer = new byte[8192]; int n; long count = 0;
            int limit = small == null ? MAX_ENTRY : 1024;
            while ((n = zip.read(buffer)) != -1) {
                count += n;
                if (count > limit) throw new IOException("Archive entry too large");
                digest.update(buffer, 0, n);
                if (small != null) small.write(buffer, 0, n);
            }
            if (count == 0) throw new IOException("Invalid backup entry size");
            if (small != null) manifest = small.toByteArray(); else digests.put(name, hex(digest.digest()));
            zip.closeEntry();
        }
        if (names.size() != 3 || manifest == null || !digests.containsKey(MESSAGES) || !digests.containsKey(SETTINGS)) throw new IOException("Incomplete archive");
        String expected = HEADER + digests.get(MESSAGES) + "  " + MESSAGES + "\n"
                + digests.get(SETTINGS) + "  " + SETTINGS + "\n";
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), manifest)) throw new IOException("Backup checksum mismatch");
    }

    /** Fully validates the container before returning any content to the caller. */
    public static Contents read(InputStream input) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        ZipInputStream zip = new ZipInputStream(input);
        ZipEntry entry;
        try {
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory() || !(MESSAGES.equals(name) || SETTINGS.equals(name) || MANIFEST.equals(name)) || files.containsKey(name)) {
                    throw new InvalidArchiveException("Invalid or duplicate archive entry");
                }
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                int limit = MANIFEST.equals(name) ? 1024 : MAX_ENTRY;
                while ((n = zip.read(buffer)) != -1) {
                    if (bytes.size() > limit - n) throw new InvalidArchiveException("Archive entry too large");
                    bytes.write(buffer, 0, n);
                }
                files.put(name, bytes.toByteArray());
                zip.closeEntry();
            }
        } catch (ZipException e) {
            throw new InvalidArchiveException("Corrupt backup archive", e);
        }
        if (files.size() != 3) throw new InvalidArchiveException("Incomplete archive");
        byte[] messages = files.get(MESSAGES), settings = files.get(SETTINGS);
        validateInput(messages); validateInput(settings);
        String expected = HEADER + hex(hash(messages)) + "  " + MESSAGES + "\n"
                + hex(hash(settings)) + "  " + SETTINGS + "\n";
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), files.get(MANIFEST))) {
            throw new InvalidArchiveException("Backup checksum mismatch");
        }
        return new Contents(messages, settings);
    }

    private static void validateInput(byte[] data) throws IOException {
        if (data == null || data.length == 0 || data.length > MAX_ENTRY) throw new InvalidArchiveException("Invalid backup entry size");
    }
    private static void validateFile(File file) throws IOException {
        if (file == null || !file.isFile() || file.length() == 0 || file.length() > MAX_ENTRY) throw new IOException("Invalid backup entry size");
    }
    private static String addFile(ZipOutputStream zip, String name, File file) throws IOException {
        MessageDigest digest = newDigest();
        zip.putNextEntry(new ZipEntry(name));
        long count = 0;
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) {
                count += n;
                if (count > MAX_ENTRY) throw new IOException("Archive entry too large");
                digest.update(buffer, 0, n);
                zip.write(buffer, 0, n);
            }
        }
        if (count == 0) throw new IOException("Invalid backup entry size");
        zip.closeEntry();
        return hex(digest.digest());
    }
    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void add(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name)); zip.write(data); zip.closeEntry();
    }
    private static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static String hex(byte[] bytes) {
        char[] chars = "0123456789abcdef".toCharArray();
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) { result.append(chars[(b & 255) >>> 4]); result.append(chars[b & 15]); }
        return result.toString();
    }
    public static final class Contents {
        public final byte[] messages;
        public final byte[] settings;
        private Contents(byte[] messages, byte[] settings) { this.messages = messages; this.settings = settings; }
    }
}
