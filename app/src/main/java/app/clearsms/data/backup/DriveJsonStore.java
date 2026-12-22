package app.clearsms.data.backup;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.io.File;
import java.net.URLEncoder;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only returns files owned by this feature in the app's hidden Drive folder. */
public final class DriveJsonStore implements DriveBackupCoordinator.Store {
    private static final String BACKUP_NAME = "clearsms-backup.zip";
    private static final Pattern TIMESTAMP = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d{1,9}))?(Z|[+-]\\d{2}:\\d{2})");
    private final DriveHttpTransport transport;
    private final String token;
    public DriveJsonStore(DriveHttpTransport transport, String token) { this.transport = transport; this.token = token; }
    @Override public DriveBackupCoordinator.RemoteFile upload(byte[] archive) throws IOException {
        try { return parse(new JSONObject(transport.uploadCandidate(token, archive))); }
        catch (JSONException e) { throw new IOException("Invalid Drive upload response", e); }
    }
    @Override public DriveBackupCoordinator.RemoteFile upload(File archive) throws IOException {
        return upload(archive, null);
    }
    @Override public DriveBackupCoordinator.RemoteFile upload(File archive, DriveHttpTransport.ProgressListener progress) throws IOException {
        try { return parse(new JSONObject(transport.uploadCandidate(token, archive, progress))); }
        catch (JSONException e) { throw new IOException("Invalid Drive upload response", e); }
    }
    @Override public List<DriveBackupCoordinator.RemoteFile> list() throws IOException {
        List<DriveBackupCoordinator.RemoteFile> files = new ArrayList<>();
        String page = null; int pages = 0;
        do {
            if (++pages > 100) throw new IOException("Too many Drive results");
            try {
                JSONObject root = new JSONObject(transport.listAppData(token, page == null ? null : URLEncoder.encode(page, "UTF-8")));
                JSONArray entries = root.getJSONArray("files");
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject entry = entries.getJSONObject(i);
                    if (BACKUP_NAME.equals(entry.optString("name"))) files.add(parse(entry));
                }
                page = root.optString("nextPageToken", "");
                if (page.isEmpty()) page = null;
            } catch (JSONException e) { throw new IOException("Invalid Drive listing", e); }
        } while (page != null);
        return files;
    }
    @Override public void delete(String id) throws IOException { transport.delete(token, id); }
    private static DriveBackupCoordinator.RemoteFile parse(JSONObject obj) throws IOException, JSONException {
        if (!BACKUP_NAME.equals(obj.getString("name"))) throw new IOException("Unexpected Drive file");
        String id = obj.getString("id"), sha = obj.getString("sha256Checksum");
        long size = obj.getLong("size");
        String created = obj.getString("createdTime");
        return new DriveBackupCoordinator.RemoteFile(id, sha, size, parseTimestamp(created));
    }

    // SimpleDateFormat treats .1 as one millisecond; RFC 3339 means 100 ms.
    // Normalize fractions and offsets without requiring java.time on API 23.
    static long parseTimestamp(String value) throws IOException {
        Matcher match = TIMESTAMP.matcher(value);
        if (!match.matches()) throw new IOException("Invalid Drive timestamp");
        String fraction = match.group(2);
        String millis = fraction == null ? "000" : (fraction + "000").substring(0, 3);
        String zone = match.group(3);
        if (!zone.equals("Z")) {
            int hours = Integer.parseInt(zone.substring(1, 3));
            int minutes = Integer.parseInt(zone.substring(4, 6));
            if (hours > 23 || minutes > 59) throw new IOException("Invalid Drive timestamp");
            zone = zone.replace(":", "");
        } else zone = "+0000";
        String normalized = match.group(1) + "." + millis + zone;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        fmt.setLenient(false);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        ParsePosition position = new ParsePosition(0);
        java.util.Date parsed = fmt.parse(normalized, position);
        if (parsed == null || position.getIndex() != normalized.length()) throw new IOException("Invalid Drive timestamp");
        return parsed.getTime();
    }
}
