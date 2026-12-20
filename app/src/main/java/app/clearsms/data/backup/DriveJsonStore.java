package app.clearsms.data.backup;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.net.URLEncoder;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** Only returns files owned by this feature in the app's hidden Drive folder. */
public final class DriveJsonStore implements DriveBackupCoordinator.Store {
    private static final String BACKUP_NAME = "clearsms-backup.zip";
    private final DriveHttpTransport transport;
    private final String token;
    public DriveJsonStore(DriveHttpTransport transport, String token) { this.transport = transport; this.token = token; }
    @Override public DriveBackupCoordinator.RemoteFile upload(byte[] archive) throws IOException {
        try { return parse(new JSONObject(transport.uploadCandidate(token, archive))); }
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
        try {
            SimpleDateFormat fmt = new SimpleDateFormat(created.contains(".") ? "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'" : "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            fmt.setLenient(false); fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            return new DriveBackupCoordinator.RemoteFile(id, sha, size, fmt.parse(created).getTime());
        } catch (ParseException | NullPointerException e) { throw new IOException("Invalid Drive timestamp", e); }
    }
}
