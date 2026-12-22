package app.clearsms.data.backup;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.IOException;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class DriveBackupCoordinatorTest {
    private static final byte[] BACKUP = "new backup".getBytes(StandardCharsets.UTF_8);
    private static class FakeStore implements DriveBackupCoordinator.Store {
        boolean corrupt, listFails, cleanupFails, listMismatch, uploadFails, missingCandidate;
        List<String> deleted = new ArrayList<>();
        DriveBackupCoordinator.RemoteFile candidate;
        public DriveBackupCoordinator.RemoteFile upload(byte[] data) throws IOException {
            if (uploadFails) throw new IOException("upload interrupted");
            return candidate = new DriveBackupCoordinator.RemoteFile("candidate", corrupt ? "bad" : DriveBackupCoordinator.sha256(data), data.length, 200);
        }
        public DriveBackupCoordinator.RemoteFile upload(File data) throws IOException {
            return upload(data, null);
        }
        public DriveBackupCoordinator.RemoteFile upload(File data, DriveHttpTransport.ProgressListener progress) throws IOException {
            if (progress != null) progress.onProgress(0L, data.length());
            if (uploadFails) throw new IOException("upload interrupted");
            if (progress != null) progress.onProgress(data.length(), data.length());
            return candidate = new DriveBackupCoordinator.RemoteFile("candidate", corrupt ? "bad" : DriveBackupCoordinator.sha256(data), data.length(), 200);
        }
        public List<DriveBackupCoordinator.RemoteFile> list() throws IOException {
            if (listFails) throw new IOException("offline");
            if (missingCandidate) return Collections.singletonList(new DriveBackupCoordinator.RemoteFile("old", "ignored", 1, 100));
            DriveBackupCoordinator.RemoteFile listed = listMismatch
                ? new DriveBackupCoordinator.RemoteFile(candidate.id, "wrong", candidate.size, candidate.createdAtMs)
                : candidate;
            return Arrays.asList(new DriveBackupCoordinator.RemoteFile("old", "ignored", 1, 100), listed,
                new DriveBackupCoordinator.RemoteFile("newer", "ignored", 1, 300));
        }
        public void delete(String id) throws IOException {
            if (cleanupFails) throw new IOException("offline");
            deleted.add(id);
        }
    }
    @Test public void publishesBeforePruningAndDoesNotDeleteNewerUpload() throws Exception {
        FakeStore store = new FakeStore();
        DriveBackupCoordinator.Outcome result = new DriveBackupCoordinator(store).publish(BACKUP);
        assertEquals(Collections.singletonList("old"), store.deleted);
        assertEquals(0, result.cleanupFailures);
    }
    @Test public void interruptedUploadNeverDeletesOldBackup() throws Exception {
        FakeStore store = new FakeStore(); store.uploadFails = true;
        try { new DriveBackupCoordinator(store).publish(BACKUP); fail("upload failure ignored"); }
        catch (IOException expected) { assertTrue(store.deleted.isEmpty()); }
    }
    @Test public void unlistedCandidateNeverDeletesOldBackup() throws Exception {
        FakeStore store = new FakeStore(); store.missingCandidate = true;
        try { new DriveBackupCoordinator(store).publish(BACKUP); fail("missing upload accepted"); }
        catch (IOException expected) { assertTrue(store.deleted.isEmpty()); }
    }
    @Test public void failedVerificationNeverDeletesOldBackup() throws Exception {
        FakeStore store = new FakeStore(); store.corrupt = true;
        try { new DriveBackupCoordinator(store).publish(BACKUP); fail("corruption accepted"); }
        catch (IOException expected) { assertTrue(store.deleted.isEmpty()); }
    }
    @Test public void listingFailureNeverDeletesOldBackup() throws Exception {
        FakeStore store = new FakeStore(); store.listFails = true;
        try { new DriveBackupCoordinator(store).publish(BACKUP); fail("listing failure ignored"); }
        catch (IOException expected) { assertTrue(store.deleted.isEmpty()); }
    }
    @Test public void cleanupFailureIsReportedWithoutLosingNewBackup() throws Exception {
        FakeStore store = new FakeStore(); store.cleanupFails = true;
        assertEquals(1, new DriveBackupCoordinator(store).publish(BACKUP).cleanupFailures);
    }
    @Test public void changedCandidateInListingNeverDeletesOldBackup() throws Exception {
        FakeStore store = new FakeStore(); store.listMismatch = true;
        try { new DriveBackupCoordinator(store).publish(BACKUP); fail("changed candidate accepted"); }
        catch (IOException expected) { assertTrue(store.deleted.isEmpty()); }
    }

    @Test public void fileUploadConfirmsIntegrityBeforeDeletingOldBackup() throws Exception {
        File archive = File.createTempFile("drive-upload", ".zip");
        try {
            try (FileOutputStream out = new FileOutputStream(archive)) { out.write(BACKUP); }
            FakeStore ok = new FakeStore();
            new DriveBackupCoordinator(ok).publish(archive);
            assertEquals(Collections.singletonList("old"), ok.deleted);
            FakeStore bad = new FakeStore(); bad.corrupt = true;
            try { new DriveBackupCoordinator(bad).publish(archive); fail("bad checksum accepted"); }
            catch (IOException expected) { assertTrue(bad.deleted.isEmpty()); }
        } finally { archive.delete(); }
    }

    @Test public void verifyingRunsAfterUploadReachesFullProgressAndBeforePruning() throws Exception {
        File archive = File.createTempFile("drive-order", ".zip");
        try {
            try (FileOutputStream out = new FileOutputStream(archive)) { out.write(BACKUP); }
            List<String> events = new ArrayList<>();
            DriveBackupCoordinator.Store store = new DriveBackupCoordinator.Store() {
                DriveBackupCoordinator.RemoteFile candidate;
                public DriveBackupCoordinator.RemoteFile upload(byte[] data) throws IOException { throw new IOException("unused"); }
                public DriveBackupCoordinator.RemoteFile upload(File data, DriveHttpTransport.ProgressListener progress) throws IOException {
                    progress.onProgress(0L, data.length());
                    progress.onProgress(data.length(), data.length());
                    events.add("uploaded");
                    return candidate = new DriveBackupCoordinator.RemoteFile("candidate", DriveBackupCoordinator.sha256(data), data.length(), 200);
                }
                public List<DriveBackupCoordinator.RemoteFile> list() {
                    events.add("list");
                    return Arrays.asList(new DriveBackupCoordinator.RemoteFile("old", "ignored", 1, 100), candidate);
                }
                public void delete(String id) { events.add("delete:" + id); }
            };
            new DriveBackupCoordinator(store).publish(
                archive,
                (uploaded, total) -> events.add("progress:" + uploaded + "/" + total),
                () -> events.add("verifying")
            );
            assertEquals(Arrays.asList(
                "progress:0/" + BACKUP.length,
                "progress:" + BACKUP.length + "/" + BACKUP.length,
                "uploaded",
                "verifying",
                "list",
                "delete:old"
            ), events);
        } finally { archive.delete(); }
    }

    @Test public void failedUploadNeverEntersVerifyingOrDeletesOldBackup() throws Exception {
        File archive = File.createTempFile("drive-fail-order", ".zip");
        try {
            try (FileOutputStream out = new FileOutputStream(archive)) { out.write(BACKUP); }
            FakeStore store = new FakeStore();
            store.uploadFails = true;
            List<String> events = new ArrayList<>();
            try {
                new DriveBackupCoordinator(store).publish(
                    archive,
                    (uploaded, total) -> events.add("progress:" + uploaded + "/" + total),
                    () -> events.add("verifying")
                );
                fail("upload failure ignored");
            } catch (IOException expected) {
                assertEquals(Collections.singletonList("progress:0/" + BACKUP.length), events);
                assertTrue(store.deleted.isEmpty());
            }
        } finally { archive.delete(); }
    }

    @Test public void failedVerificationAfterFullUploadNeverDeletesOldBackup() throws Exception {
        File archive = File.createTempFile("drive-verify-fail", ".zip");
        try {
            try (FileOutputStream out = new FileOutputStream(archive)) { out.write(BACKUP); }
            FakeStore store = new FakeStore();
            store.corrupt = true;
            List<String> events = new ArrayList<>();
            try {
                new DriveBackupCoordinator(store).publish(
                    archive,
                    (uploaded, total) -> events.add("progress:" + uploaded + "/" + total),
                    () -> events.add("verifying")
                );
                fail("verification failure ignored");
            } catch (IOException expected) {
                assertEquals(Arrays.asList(
                    "progress:0/" + BACKUP.length,
                    "progress:" + BACKUP.length + "/" + BACKUP.length,
                    "verifying"
                ), events);
                assertTrue(store.deleted.isEmpty());
            }
        } finally { archive.delete(); }
    }
}
