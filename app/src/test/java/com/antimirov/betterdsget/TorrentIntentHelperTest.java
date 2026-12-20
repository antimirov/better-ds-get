package com.antimirov.betterdsget;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pure-Java tests for capped .torrent reading, the bencode gate, magnet
 * wrapper decoding, and legacy cache cleanup. No Android or network needed.
 */
public class TorrentIntentHelperTest {

    private static final byte[] VALID_TORRENT =
            "d8:announce31:http://tracker.example.com/announce4:infod6:lengthi1e4:name1:xee"
                    .getBytes(StandardCharsets.ISO_8859_1);

    /** InputStream that records how many bytes were actually consumed. */
    private static class CountingInputStream extends InputStream {
        private final byte[] data;
        private int pos = 0;
        long consumed = 0;

        CountingInputStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            if (pos >= data.length) return -1;
            consumed++;
            return data[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int n = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            consumed += n;
            return n;
        }
    }

    private static byte[] torrentOfSize(int size) {
        byte[] data = new byte[size];
        java.util.Arrays.fill(data, (byte) 'x');
        data[0] = (byte) 'd';
        if (size > 1) data[size - 1] = (byte) 'e';
        return data;
    }

    @Test
    public void testReadValidTorrent() throws Exception {
        byte[] read = TorrentIntentHelper.readTorrentBytes(
                new ByteArrayInputStream(VALID_TORRENT), VALID_TORRENT.length, 1024);
        assertArrayEquals(VALID_TORRENT, read);
    }

    @Test
    public void testReadExactlyAtCap() throws Exception {
        byte[] data = torrentOfSize(1024);
        byte[] read = TorrentIntentHelper.readTorrentBytes(
                new ByteArrayInputStream(data), -1, 1024);
        assertEquals(1024, read.length);
    }

    @Test
    public void testReadOverCapAbortsEarly() throws Exception {
        byte[] data = torrentOfSize(1024 * 1024);
        CountingInputStream in = new CountingInputStream(data);
        try {
            TorrentIntentHelper.readTorrentBytes(in, -1, 1024);
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException e) {
            assertTrue(e.getMessage().contains("too large"));
        }
        // Aborted shortly after the cap instead of consuming the whole stream.
        assertTrue("consumed=" + in.consumed, in.consumed <= 1024 + 8192);
        assertTrue(in.consumed < data.length);
    }

    @Test
    public void testKnownSizeOverCapRejectedWithoutReading() throws Exception {
        CountingInputStream in = new CountingInputStream(torrentOfSize(2048));
        try {
            TorrentIntentHelper.readTorrentBytes(in, 2048, 1024);
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException e) {
            assertTrue(e.getMessage().contains("too large"));
        }
        assertEquals(0, in.consumed);
    }

    @Test
    public void testEmptyRejected() throws Exception {
        try {
            TorrentIntentHelper.readTorrentBytes(new ByteArrayInputStream(new byte[0]), 0, 1024);
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException e) {
            assertTrue(e.getMessage().contains("empty"));
        }
    }

    @Test
    public void testNonBencodeRejectedEarly() throws Exception {
        // e.g. an HTML error page or image renamed to .torrent
        byte[] html = ("<html><body>404 Not Found</body></html>"
                + "x".repeat(100000)).getBytes(StandardCharsets.UTF_8);
        CountingInputStream in = new CountingInputStream(html);
        try {
            TorrentIntentHelper.readTorrentBytes(in, -1, TorrentIntentHelper.MAX_TORRENT_BYTES);
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException e) {
            assertTrue(e.getMessage().contains("not a .torrent"));
        }
        assertTrue("consumed=" + in.consumed, in.consumed <= 8192);
    }

    @Test
    public void testValidateTorrentBytes() throws Exception {
        TorrentIntentHelper.validateTorrentBytes(VALID_TORRENT);
        try {
            TorrentIntentHelper.validateTorrentBytes(new byte[0]);
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException expected) {
            // ok
        }
        try {
            TorrentIntentHelper.validateTorrentBytes("not bencode".getBytes(StandardCharsets.UTF_8));
            fail("expected TorrentReadException");
        } catch (TorrentIntentHelper.TorrentReadException expected) {
            // ok
        }
    }

    // ── Magnet decoding ───────────────────────────────────────────────

    @Test
    public void testPlainMagnetPreservedExactly() {
        // Encoded dn=/tr= values (including %26, %3D and a tracker passkey)
        // must survive untouched.
        String magnet = "magnet:?xt=urn:btih:c12fe1c06bba254a9dc9f519b335aa7c1367a88a"
                + "&dn=Name%20With%26Ampersand%3DEquals"
                + "&tr=udp%3A%2F%2Ftracker.example.com%3A1337%2Fannounce%3Fpasskey%3Dabc123%26x%3D1";
        assertEquals(magnet, TorrentIntentHelper.cleanUriString(magnet));
    }

    @Test
    public void testPlainMagnetWithLiteralPercentPreserved() {
        String magnet = "magnet:?xt=urn:btih:abc&dn=100%25+Coverage";
        assertEquals(magnet, TorrentIntentHelper.cleanUriString(magnet));
    }

    @Test
    public void testFullyEncodedMagnetDecodedOnce() {
        String encoded = "magnet%3A%3Fxt%3Durn%3Abtih%3A140F9BA5D98979DAC06EEB47%26dn%3DTest%2526More";
        assertEquals("magnet:?xt=urn:btih:140F9BA5D98979DAC06EEB47&dn=Test%26More",
                TorrentIntentHelper.cleanUriString(encoded));
    }

    @Test
    public void testDoubleEncodedMagnetDecodedTwice() {
        String doubleEncoded = "magnet%253A%253Fxt%253Durn%253Abtih%253A140F9BA5D98979DAC06EEB47";
        assertTrue(TorrentIntentHelper.cleanUriString(doubleEncoded)
                .startsWith("magnet:?xt=urn:btih:"));
    }

    @Test
    public void testWrapperParamDecodedOnly() {
        String wrapped = "synodownload://add?url=magnet%3A%3Fxt%3Durn%3Abtih%3Aabc%26dn%3DTest%2526More";
        assertEquals("magnet:?xt=urn:btih:abc&dn=Test%26More",
                TorrentIntentHelper.cleanUriString(wrapped));
    }

    @Test
    public void testExpoWrappedMagnet() {
        String expoWrapped = "exp://192.168.1.50:8081/--/magnet:?xt=urn:btih:dexter&dn=A%26B";
        assertEquals("magnet:?xt=urn:btih:dexter&dn=A%26B",
                TorrentIntentHelper.cleanUriString(expoWrapped));
    }

    @Test
    public void testCleanUriStringNullAndEmpty() {
        assertEquals("", TorrentIntentHelper.cleanUriString(null));
        assertEquals("", TorrentIntentHelper.cleanUriString(""));
    }

    // ── Legacy cache cleanup ──────────────────────────────────────────

    @Test
    public void testCleanupLegacyTorrentCache() throws IOException {
        File dir = Files.createTempDirectory("bdg-cache-test").toFile();
        try {
            File torrent = new File(dir, "old.torrent");
            File upper = new File(dir, "OLD2.TORRENT");
            File other = new File(dir, "keep.txt");
            File subDir = new File(dir, "sub.torrent");
            assertTrue(torrent.createNewFile());
            assertTrue(upper.createNewFile());
            assertTrue(other.createNewFile());
            assertTrue(subDir.mkdir());

            TorrentIntentHelper.cleanupLegacyTorrentCache(dir);

            assertFalse(torrent.exists());
            assertFalse(upper.exists());
            assertTrue(other.exists());
            assertTrue(subDir.exists());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            new File(dir, "keep.txt").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(dir, "sub.torrent").delete();
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }
}
