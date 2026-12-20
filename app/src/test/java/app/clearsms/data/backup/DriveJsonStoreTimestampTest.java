package app.clearsms.data.backup;

import org.junit.Test;
import java.io.IOException;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class DriveJsonStoreTimestampTest {
    @Test public void supportsFractionsAndOffsets() throws Exception {
        long base = DriveJsonStore.parseTimestamp("2026-12-19T01:41:00Z");
        assertEquals(base + 100, DriveJsonStore.parseTimestamp("2026-12-19T01:41:00.1Z"));
        assertEquals(base + 123, DriveJsonStore.parseTimestamp("2026-12-19T01:41:00.123456789Z"));
        assertEquals(base, DriveJsonStore.parseTimestamp("2026-12-19T07:11:00+05:30"));
        assertEquals(base, DriveJsonStore.parseTimestamp("2026-12-18T20:41:00-05:00"));
    }

    @Test public void rejectsInvalidTimestamps() throws Exception {
        for (String input : new String[]{"2026-02-30T01:41:00Z", "2026-12-19T01:41:00.1234567890Z", "2026-12-19T01:41:00+24:00", "2026-12-19T01:41:00Zjunk"}) {
            try {
                DriveJsonStore.parseTimestamp(input);
                fail("Accepted invalid timestamp: " + input);
            } catch (IOException expected) { }
        }
    }
}
