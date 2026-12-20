package com.antimirov.betterdsget;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * Native Android Intent helper for magnet links, synodownload:// links, and .torrent files
 * (including permission-gated content:// URIs from Firefox, Chrome, Gmail, and file managers).
 *
 * .torrent files are read off the UI thread, with a strict size cap and a cheap
 * bencode sanity gate, because the sending app/website is untrusted: an unbounded
 * synchronous read could ANR or OOM the app at cold start.
 */
public class TorrentIntentHelper {
    private static final String TAG = "TorrentIntentHelper";

    /**
     * Hard cap for .torrent files. Real torrents are normally well under a few MB
     * (even huge multi-file torrents with many pieces); 20 MB is generous headroom
     * while bounding memory a malicious sender can make us allocate.
     */
    public static final int MAX_TORRENT_BYTES = 20 * 1024 * 1024;

    public static class IncomingPayload {
        public final boolean isTorrentFile;
        public final String urlOrMagnet;
        public final String fileName;
        public final byte[] fileBytes;

        public IncomingPayload(boolean isTorrentFile, String urlOrMagnet, String fileName, byte[] fileBytes) {
            this.isTorrentFile = isTorrentFile;
            this.urlOrMagnet = urlOrMagnet;
            this.fileName = fileName;
            this.fileBytes = fileBytes;
        }
    }

    /** User-facing failure while reading a .torrent file (too large, empty, not a torrent, unreadable). */
    public static class TorrentReadException extends Exception {
        public TorrentReadException(String message) {
            super(message);
        }

        public TorrentReadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public interface PayloadCallback {
        /** May be called on a background thread for .torrent files. */
        void onPayload(IncomingPayload payload);

        /** May be called on a background thread. Message is safe to show to the user. */
        void onError(String message);
    }

    /**
     * Parses an incoming intent. Magnet/http payloads are delivered immediately;
     * .torrent files are read on {@code executor}. Returns true if the intent was
     * recognised as a torrent/magnet intent (payload or error will follow via the
     * callback), false if it is not ours to handle.
     */
    public static boolean extractPayloadAsync(Activity activity, Intent intent,
                                              Executor executor, PayloadCallback callback) {
        if (activity == null || intent == null || callback == null) {
            return false;
        }
        if (!Intent.ACTION_VIEW.equals(intent.getAction()) && !Intent.ACTION_SEND.equals(intent.getAction())) {
            return false;
        }

        Uri uri = intent.getData();
        if (uri == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0) {
            uri = intent.getClipData().getItemAt(0).getUri();
        }
        if (uri == null && intent.getParcelableExtra(Intent.EXTRA_STREAM) instanceof Uri) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";
        // Scheme only: magnet URIs can carry private tracker passkeys in tr= params.
        Log.d(TAG, "Inspecting incoming intent, scheme=" + scheme);

        if ("magnet".equals(scheme) || "synodownload".equals(scheme) || "synodownloads".equals(scheme)) {
            callback.onPayload(new IncomingPayload(false, cleanUriString(uri.toString()), null, null));
            return true;
        }

        if ("content".equals(scheme) || "file".equals(scheme)) {
            readTorrentUriAsync(activity, uri, executor, callback);
            return true;
        }

        if ("http".equals(scheme) || "https".equals(scheme)) {
            callback.onPayload(new IncomingPayload(false, uri.toString(), null, null));
            return true;
        }

        return false;
    }

    /** Reads a .torrent URI on {@code executor}; never blocks the calling (UI) thread. */
    public static void readTorrentUriAsync(Activity activity, Uri uri,
                                           Executor executor, PayloadCallback callback) {
        executor.execute(() -> {
            try {
                callback.onPayload(readTorrentUriBlocking(activity, uri));
            } catch (TorrentReadException e) {
                callback.onError(e.getMessage());
            } catch (Exception e) {
                Log.e(TAG, "Failed to read torrent URI: " + e.getClass().getSimpleName());
                callback.onError("Could not read the .torrent file");
            }
        });
    }

    /**
     * Blocking capped read. Must be called off the UI thread.
     * The bytes are kept in memory only; no cache copy is written (the old cache
     * file was never re-read, persisted torrent contents indefinitely, and
     * same-name files overwrote each other).
     */
    public static IncomingPayload readTorrentUriBlocking(Activity activity, Uri uri)
            throws TorrentReadException {
        if (activity == null || uri == null) {
            throw new TorrentReadException("Could not read the .torrent file");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.US) : "";

        try {
            if ("content".equals(scheme)) {
                ContentResolver resolver = activity.getContentResolver();
                String[] nameAndSize = queryDisplayNameAndSize(resolver, uri);
                String resolvedName = nameAndSize[0];
                long expectedSize = parseLongOrUnknown(nameAndSize[1]);
                if (resolvedName == null || resolvedName.trim().isEmpty()) {
                    resolvedName = "intent_upload_" + System.currentTimeMillis() + ".torrent";
                } else if (!resolvedName.toLowerCase(Locale.US).endsWith(".torrent")) {
                    resolvedName = resolvedName + ".torrent";
                }
                resolvedName = new File(resolvedName).getName();

                try (InputStream is = resolver.openInputStream(uri)) {
                    if (is == null) {
                        throw new TorrentReadException("Could not read the .torrent file");
                    }
                    byte[] bytes = readTorrentBytes(is, expectedSize, MAX_TORRENT_BYTES);
                    return new IncomingPayload(true, null, resolvedName, bytes);
                }
            } else if ("file".equals(scheme)) {
                String path = uri.getPath();
                if (path == null) {
                    throw new TorrentReadException("Could not read the .torrent file");
                }
                File f = new File(path);
                if (!f.isFile()) {
                    throw new TorrentReadException("Could not read the .torrent file");
                }
                try (InputStream is = new FileInputStream(f)) {
                    byte[] bytes = readTorrentBytes(is, f.length(), MAX_TORRENT_BYTES);
                    return new IncomingPayload(true, null, f.getName(), bytes);
                }
            }
        } catch (TorrentReadException e) {
            throw e;
        } catch (IOException e) {
            throw new TorrentReadException("Could not read the .torrent file", e);
        }
        throw new TorrentReadException("Could not read the .torrent file");
    }

    /**
     * Deletes .torrent copies left in the cache dir by older versions, which
     * cached every received torrent under its display name and never cleaned up.
     * Call off the UI thread.
     */
    public static void cleanupLegacyTorrentCache(Activity activity) {
        if (activity != null) {
            cleanupLegacyTorrentCache(activity.getCacheDir());
        }
    }

    static void cleanupLegacyTorrentCache(File cacheDir) {
        if (cacheDir == null) return;
        File[] files = cacheDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".torrent")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // ── Capped, validated torrent reading (pure Java, unit-tested) ────

    /**
     * Reads at most {@code maxBytes} from {@code in}, aborting as soon as the cap
     * is exceeded (without consuming the rest of the stream). Rejects empty input
     * and anything whose first byte is not 'd': a .torrent file is a bencoded
     * dictionary, so it must start with 'd'. That single-byte gate is deliberately
     * cheap — full bencode parsing is Download Station's job — but it stops us
     * buffering/uploading arbitrary files (images, videos, HTML error pages)
     * that were merely named *.torrent.
     */
    public static byte[] readTorrentBytes(InputStream in, long expectedSize, int maxBytes)
            throws IOException, TorrentReadException {
        if (expectedSize > maxBytes) {
            throw tooLarge(maxBytes);
        }
        int initialCapacity = expectedSize > 0 ? (int) Math.min(expectedSize, maxBytes) : 8192;
        CappedBuffer out = new CappedBuffer(initialCapacity);
        byte[] buffer = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (n == 0) continue;
            if (total == 0 && buffer[0] != (byte) 'd') {
                throw new TorrentReadException("That file is not a .torrent file");
            }
            total += n;
            if (total > maxBytes) {
                throw tooLarge(maxBytes);
            }
            out.write(buffer, 0, n);
        }
        byte[] bytes = out.finish();
        validateTorrentBytes(bytes);
        return bytes;
    }

    public static void validateTorrentBytes(byte[] bytes) throws TorrentReadException {
        if (bytes == null || bytes.length == 0) {
            throw new TorrentReadException("That .torrent file is empty");
        }
        if (bytes[0] != (byte) 'd') {
            throw new TorrentReadException("That file is not a .torrent file");
        }
    }

    private static TorrentReadException tooLarge(int maxBytes) {
        return new TorrentReadException(
                "That .torrent file is too large (limit " + (maxBytes / (1024 * 1024)) + " MB)");
    }

    /** ByteArrayOutputStream that can hand back its buffer without a second copy when exactly full. */
    private static class CappedBuffer extends ByteArrayOutputStream {
        CappedBuffer(int capacity) {
            super(capacity);
        }

        byte[] finish() {
            return count == buf.length ? buf : Arrays.copyOf(buf, count);
        }
    }

    private static long parseLongOrUnknown(String value) {
        if (value == null) return -1L;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static String[] queryDisplayNameAndSize(ContentResolver resolver, Uri uri) {
        String name = null;
        String size = null;
        try (Cursor cursor = resolver.query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (nameIdx >= 0) {
                    name = cursor.getString(nameIdx);
                }
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = String.valueOf(cursor.getLong(sizeIdx));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not query OpenableColumns: " + e.getClass().getSimpleName());
        }
        return new String[]{name, size};
    }

    // ── Magnet / wrapper decoding ─────────────────────────────────────

    /**
     * Normalises a magnet/synodownload string without corrupting it.
     *
     * A plain magnet URI is returned untouched: its dn=/tr= values are already
     * percent-encoded, and decoding the whole string (the old behaviour) turned
     * e.g. dn=Name%26More into a spurious extra parameter and mangled tracker
     * URLs. Only a wrapper is decoded: an Expo-style "/--/" prefix, a wrapper
     * query parameter carrying an encoded magnet, or a fully percent-encoded
     * magnet (possibly double-encoded) is unwrapped/decoded — at most twice,
     * and only while the scheme itself is still encoded.
     */
    public static String cleanUriString(String url) {
        if (url == null) return "";
        String target = url.trim();

        int wrapper = target.indexOf("/--/");
        if (wrapper >= 0) {
            target = target.substring(wrapper + "/--/".length());
        }

        if (startsWithIgnoreCase(target, "magnet:")) {
            return target;
        }

        // Wrapper carrying an encoded magnet as a parameter value,
        // e.g. synodownload://add?url=magnet%3A%3Fxt%3D...
        int encodedMagnet = indexOfEncodedMagnet(target);
        if (encodedMagnet >= 0) {
            return decodeEncodedMagnet(target.substring(encodedMagnet));
        }

        // Wrapper carrying a plain magnet as a parameter value.
        int plainMagnet = indexOfIgnoreCase(target, "magnet:");
        if (plainMagnet > 0) {
            return target.substring(plainMagnet);
        }

        return target;
    }

    private static int indexOfEncodedMagnet(String s) {
        int single = indexOfIgnoreCase(s, "magnet%3a");
        int dbl = indexOfIgnoreCase(s, "magnet%253a");
        if (single < 0) return dbl;
        if (dbl < 0) return single;
        return Math.min(single, dbl);
    }

    private static String decodeEncodedMagnet(String encoded) {
        String result = encoded;
        for (int i = 0; i < 2 && (startsWithIgnoreCase(result, "magnet%3a")
                || startsWithIgnoreCase(result, "magnet%253a")); i++) {
            try {
                result = URLDecoder.decode(result, StandardCharsets.UTF_8.name());
            } catch (UnsupportedEncodingException | IllegalArgumentException e) {
                break;
            }
        }
        return result;
    }

    private static boolean startsWithIgnoreCase(String s, String prefix) {
        return s.length() >= prefix.length()
                && s.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static int indexOfIgnoreCase(String s, String needle) {
        int max = s.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }
}
