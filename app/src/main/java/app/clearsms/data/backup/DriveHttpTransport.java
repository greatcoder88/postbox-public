package app.clearsms.data.backup;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Low-level Drive v3 transport. The caller obtains fresh scoped tokens and coordinates backups. */
public final class DriveHttpTransport {
    public interface ProgressListener {
        void onProgress(long transferred, long total);
    }

    private static final int RESPONSE_LIMIT = 1024 * 1024;
    private static final long PROGRESS_STEP_BYTES = 64L * 1024L;
    private final String apiBase;
    private final String uploadBase;

    public DriveHttpTransport() { this("https://www.googleapis.com/drive/v3", "https://www.googleapis.com/upload/drive/v3"); }
    // Injected endpoints are for isolated tests; the application must use the default constructor.
    DriveHttpTransport(String apiBase, String uploadBase) { this.apiBase = apiBase; this.uploadBase = uploadBase; }

    /** Returns the account identity for display and preventing cross-account uploads. */
    public String account(String token) throws IOException {
        return request("GET", apiBase + "/about?fields=user(emailAddress%2CpermissionId)", token, null, null, RESPONSE_LIMIT);
    }

    /** Returns metadata JSON; the caller must parse and validate fields and pagination. */
    public String listAppData(String token, String encodedPageToken) throws IOException {
        String url = apiBase + "/files?spaces=appDataFolder&fields=nextPageToken%2Cfiles(id%2Cname%2Csize%2Csha256Checksum%2CcreatedTime)&pageSize=100";
        if (encodedPageToken != null && !encodedPageToken.isEmpty()) url += "&pageToken=" + encodedPageToken;
        return request("GET", url, token, null, null, RESPONSE_LIMIT);
    }

    /** Creates a separate candidate file. This does not remove a previous backup. */
    public String uploadCandidate(String token, byte[] archive) throws IOException {
        if (archive == null || archive.length == 0) throw new IOException("Empty backup");
        String boundary = "clearsms_" + UUID.randomUUID().toString().replace("-", "");
        String meta = "{\"name\":\"clearsms-backup.zip\",\"parents\":[\"appDataFolder\"]}";
        byte[] prefix = ("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" + meta
                + "\r\n--" + boundary + "\r\nContent-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = open(uploadBase + "/files?uploadType=multipart&fields=id%2Cname%2Csize%2Csha256Checksum%2CcreatedTime", token);
        try {
            conn.setRequestMethod("POST"); conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary);
            conn.setFixedLengthStreamingMode((long) prefix.length + archive.length + suffix.length);
            try (OutputStream out = conn.getOutputStream()) { out.write(prefix); out.write(archive); out.write(suffix); }
            return response(conn, RESPONSE_LIMIT);
        } finally { conn.disconnect(); }
    }

    /** Upload a file without buffering its contents on the heap. */
    public String uploadCandidate(String token, File archive) throws IOException {
        return uploadCandidate(token, archive, null);
    }

    /** Upload a file without buffering its contents on the heap, reporting transferred bytes. */
    public String uploadCandidate(String token, File archive, ProgressListener progress) throws IOException {
        if (archive == null || !archive.isFile() || archive.length() == 0) throw new IOException("Empty backup");
        String boundary = "clearsms_" + UUID.randomUUID().toString().replace("-", "");
        String meta = "{\"name\":\"clearsms-backup.zip\",\"parents\":[\"appDataFolder\"]}";
        byte[] prefix = ("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" + meta
                + "\r\n--" + boundary + "\r\nContent-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        long length = archive.length();
        HttpURLConnection conn = open(uploadBase + "/files?uploadType=multipart&fields=id%2Cname%2Csize%2Csha256Checksum%2CcreatedTime", token);
        try {
            conn.setRequestMethod("POST"); conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary);
            conn.setFixedLengthStreamingMode((long) prefix.length + length + suffix.length);
            if (progress != null) progress.onProgress(0L, length);
            try (InputStream in = new FileInputStream(archive); OutputStream out = conn.getOutputStream()) {
                out.write(prefix);
                byte[] buffer = new byte[8192]; int n; long count = 0; long lastReported = 0;
                while ((n = in.read(buffer)) != -1) {
                    count += n;
                    if (count > length) throw new IOException("Backup changed during upload");
                    out.write(buffer, 0, n);
                    if (progress != null && (count - lastReported >= PROGRESS_STEP_BYTES || count == length)) {
                        lastReported = count;
                        progress.onProgress(count, length);
                    }
                }
                if (count != length) throw new IOException("Backup changed during upload");
                out.write(suffix);
            }
            return response(conn, RESPONSE_LIMIT);
        } finally { conn.disconnect(); }
    }

    /** Downloads a bounded binary backup; archive integrity must be checked before restoration. */
    public byte[] download(String token, String fileId, int maxBytes) throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            download(token, fileId, maxBytes, out);
            return out.toByteArray();
        }
    }

    /** Downloads into a caller-owned stream while enforcing the same size limit. */
    public void download(String token, String fileId, int maxBytes, OutputStream out) throws IOException {
        if (fileId == null || !fileId.matches("[A-Za-z0-9_-]+") || maxBytes <= 0) throw new IOException("Invalid download");
        HttpURLConnection conn = open(apiBase + "/files/" + fileId + "?alt=media", token);
        try {
            conn.setRequestMethod("GET"); int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new DriveHttpException(status);
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[8192]; int n; long count = 0;
                while ((n = in.read(buffer)) != -1) {
                    count += n;
                    if (count > maxBytes) throw new IOException("Backup too large");
                    out.write(buffer, 0, n);
                }
            }
        } finally { conn.disconnect(); }
    }

    /** Deletes by verified Drive file id. Caller must preserve at least one confirmed good backup. */
    public void delete(String token, String fileId) throws IOException {
        if (fileId == null || !fileId.matches("[A-Za-z0-9_-]+")) throw new IOException("Invalid Drive file id");
        request("DELETE", apiBase + "/files/" + fileId, token, null, null, RESPONSE_LIMIT);
    }

    private String request(String method, String url, String token, String type, byte[] body, int limit) throws IOException {
        HttpURLConnection conn = open(url, token);
        try {
            conn.setRequestMethod(method);
            if (body != null) { conn.setDoOutput(true); conn.setRequestProperty("Content-Type", type); try (OutputStream out = conn.getOutputStream()) { out.write(body); } }
            return response(conn, limit);
        } finally { conn.disconnect(); }
    }
    private HttpURLConnection open(String target, String token) throws IOException {
        if (token == null || token.isEmpty() || token.indexOf('\n') >= 0 || token.indexOf('\r') >= 0) throw new IOException("Missing authorization");
        HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
        conn.setConnectTimeout(15000); conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        return conn;
    }
    private String response(HttpURLConnection conn, int max) throws IOException {
        int status = conn.getResponseCode();
        if (status < 200 || status >= 300) throw new DriveHttpException(status);
        try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int n;
            while ((n = in.read(buffer)) != -1) {
                if (out.size() > max - n) throw new IOException("Drive response too large");
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8");
        }
    }
    public static final class DriveHttpException extends IOException {
        public final int status;
        DriveHttpException(int status) { super("Drive HTTP " + status); this.status = status; }
    }
}
