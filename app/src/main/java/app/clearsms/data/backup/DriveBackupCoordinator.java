package app.clearsms.data.backup;

import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** Publishes a new backup before pruning older, known-good app backups. */
public final class DriveBackupCoordinator {
    public interface Store {
        RemoteFile upload(byte[] archive) throws IOException;
        default RemoteFile upload(File archive) throws IOException { throw new IOException("File uploads unsupported"); }
        default RemoteFile upload(File archive, DriveHttpTransport.ProgressListener progress) throws IOException { return upload(archive); }
        List<RemoteFile> list() throws IOException;
        void delete(String id) throws IOException;
    }
    public static final class RemoteFile {
        public final String id, sha256;
        public final long size, createdAtMs;
        public RemoteFile(String id, String sha256, long size, long createdAtMs) {
            this.id=id; this.sha256=sha256; this.size=size; this.createdAtMs=createdAtMs;
        }
    }
    public static final class Outcome {
        public final RemoteFile uploaded;
        public final int cleanupFailures;
        Outcome(RemoteFile file, int failures) { uploaded=file; cleanupFailures=failures; }
    }
    private final Store store;
    public DriveBackupCoordinator(Store store) { this.store=store; }
    public Outcome publish(byte[] archive) throws IOException {
        if (archive==null || archive.length==0) throw new IOException("Empty backup");
        RemoteFile candidate=store.upload(archive);
        return confirmAndPrune(candidate, archive.length, sha256(archive));
    }
    public Outcome publish(File archive) throws IOException {
        return publish(archive, null);
    }
    public Outcome publish(File archive, DriveHttpTransport.ProgressListener progress) throws IOException {
        return publish(archive, progress, null);
    }
    public Outcome publish(File archive, DriveHttpTransport.ProgressListener progress, Runnable onVerifying) throws IOException {
        if (archive==null || !archive.isFile() || archive.length()==0) throw new IOException("Empty backup");
        long length=archive.length();
        String checksum=sha256(archive);
        RemoteFile candidate=store.upload(archive, progress);
        if (onVerifying != null) onVerifying.run();
        return confirmAndPrune(candidate, length, checksum);
    }
    private Outcome confirmAndPrune(RemoteFile candidate, long expectedSize, String expectedSha) throws IOException {
        if (candidate==null || candidate.id==null || candidate.id.isEmpty() || candidate.sha256==null || candidate.createdAtMs<=0 || candidate.size!=expectedSize || !candidate.sha256.equalsIgnoreCase(expectedSha)) {
            throw new IOException("Uploaded backup did not pass integrity verification");
        }
        // Fail closed if listing fails: the old copy remains untouched.
        List<RemoteFile> all=store.list();
        if (all==null) throw new IOException("Could not list backups");
        boolean found=false;
        for (RemoteFile item:all) {
            if (item!=null && candidate.id.equals(item.id)
                    && item.size==candidate.size && item.sha256!=null
                    && item.sha256.equalsIgnoreCase(candidate.sha256)) found=true;
        }
        if (!found) throw new IOException("Uploaded backup could not be confirmed in Drive");
        int failed=0;
        for (RemoteFile old:all) {
            // Never delete a same-time or newer upload, including one from another device.
            if (old==null || old.id==null || old.createdAtMs<=0 || candidate.id.equals(old.id) || old.createdAtMs>=candidate.createdAtMs) continue;
            try { store.delete(old.id); } catch (IOException e) { failed++; }
        }
        return new Outcome(candidate,failed);
    }
    public static String sha256(byte[] input) {
        try {
            byte[] b=MessageDigest.getInstance("SHA-256").digest(input);
            char[] digits="0123456789abcdef".toCharArray();
            StringBuilder result=new StringBuilder(64);
            for (byte value:b) { result.append(digits[(value & 255) >>> 4]); result.append(digits[value & 15]); }
            return result.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public static String sha256(File input) throws IOException {
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try (InputStream in=new FileInputStream(input)) {
                byte[] buffer=new byte[8192]; int n;
                while ((n=in.read(buffer))!=-1) digest.update(buffer,0,n);
            }
            byte[] b=digest.digest(); char[] digits="0123456789abcdef".toCharArray();
            StringBuilder result=new StringBuilder(64);
            for(byte value:b){result.append(digits[(value & 255) >>> 4]);result.append(digits[value & 15]);}
            return result.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
