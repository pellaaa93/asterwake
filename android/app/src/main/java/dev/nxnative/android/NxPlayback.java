package dev.nxnative.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONException;
import org.json.JSONObject;

/** Per-card RomFS source. The original dump and its prepared pack still own the card. */
final class NxPlayback {
    private NxPlayback() {}

    private static final AtomicBoolean checking = new AtomicBoolean();

    static boolean beginCheck() { return checking.compareAndSet(false, true); }
    static void endCheck() { checking.set(false); }

    private static String cardKey(String title, File game) {
        return UUID.nameUUIDFromBytes((title + "\n" + GameList.canon(game.getPath())).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static AtomicFile settings(Context c, String title, File game) {
        return new AtomicFile(new File(c.getFilesDir(), "nx-playback/" + cardKey(title, game) + ".json"));
    }

    private static JSONObject read(Context c, String title, File game) throws IOException {
        try {
            return new JSONObject(new String(settings(c, title, game).readFully(), StandardCharsets.UTF_8));
        } catch (FileNotFoundException e) {
            return null;
        } catch (JSONException e) {
            throw new IOException(Tx.s(R.string.nx_pick_again), e);
        }
    }

    private static void write(Context c, String title, File game, JSONObject next) throws IOException {
        AtomicFile file = settings(c, title, game);
        FileOutputStream out = file.startWrite();
        try {
            out.write(next.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (IOException e) {
            file.failWrite(out);
            throw e;
        }
    }

    enum Source { ORIGINAL, NX, SAVED_NX }

    static Source source(Context c, Game g) {
        try {
            JSONObject data = read(c, g.titleId, new File(g.gameDir));
            if (data == null) return Source.ORIGINAL;
            return data.optBoolean("enabled") ? Source.NX : Source.SAVED_NX;
        } catch (IOException e) {
            return Source.ORIGINAL;
        }
    }

    static boolean checking() { return checking.get(); }

    static synchronized void enable(Context c, Game g, boolean on) throws IOException {
        File game = new File(g.gameDir);
        JSONObject data = read(c, g.titleId, game);
        if (data == null || checking()) return;
        try {
            write(c, g.titleId, game, data.put("enabled", on));
        } catch (JSONException e) {
            throw new IOException(Tx.s(R.string.nx_pick_again), e);
        }
    }

    /** Cheap invalidation for advice only. The NUP header includes the SHA-256 of its file index.
     * An adjacent update can change which package Play selects without changing the base file. */
    private static String adviceStamp(File game, Pack pack) throws IOException {
        StringBuilder stamp = new StringBuilder();
        try (Nup.Source input = Nup.source(game)) {
            byte[] header = new byte[128];
            input.read(0, header, 0, header.length);
            stamp.append(input.key).append(UUID.nameUUIDFromBytes(header));
        }
        stamp.append('|').append(pack.titleId).append('|').append(pack.version).append('|').append(pack.romfsRel)
                .append('|').append(pack.builds).append('|').append(pack.sourceBuilds);
        if (!Nup.picked(game)) {
            File[] others = game.getAbsoluteFile().getParentFile().listFiles(f -> !f.equals(game) && Nup.extOf(f.getName()) != null);
            if (others != null) {
                Arrays.sort(others);
                for (File other : others) stamp.append('|').append(other.getName()).append('|').append(other.length()).append('|').append(other.lastModified());
            }
        }
        return UUID.nameUUIDFromBytes(stamp.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Use the same version, companion and base selection as Play. Never use this hint to validate a launch. */
    static long largestCompressed(Context c, Game g) {
        try {
            File game = new File(g.gameDir);
            Pack pack = Pack.read(new File(g.packDir));
            String key = cardKey(g.titleId, game);
            String stamp = adviceStamp(game, pack);
            android.content.SharedPreferences cache = Prefs.open(c, "nx-advice-v1");
            if (stamp.equals(cache.getString(key, null))) {
                long result = cache.getLong(key + ".bytes", -1);
                if (result >= 0) {
                    android.util.Log.d("asterwake-nx", "saved advice " + g.titleId);
                    return result;
                }
            }
            String path = pack.romfsPath(game);
            Nup.Ref ref = Nup.parse(path);
            if (ref == null || !"romfs".equals(ref.sub)) return -1;
            Nup nup = Nup.open(new File(ref.path));
            long result = nup.largestCompressedRomfs(nup.resolve(ref.selector));
            if (result >= 0) cache.edit().putString(key, stamp).putLong(key + ".bytes", result).apply();
            return result;
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            return -1;
        }
    }

    private static boolean supports(Pack pack) {
        return pack.program == 0 && pack.romfsProgram.isEmpty();
    }

    static boolean canConvert(Context c, Game g) {
        File file = new File(g.gameDir);
        if (!file.getName().endsWith(Nup.EXT) || !(PickedNup.is(c, file) || file.isFile() && file.canRead())) return false;
        try {
            Pack pack = Pack.read(new File(g.packDir));
            return g.titleId.equals(pack.titleId) && supports(pack);
        } catch (IOException e) {
            return false;
        }
    }

    static ParcelFileDescriptor conversionInput(Context c, Game g) throws IOException {
        File file = new File(g.gameDir);
        return PickedNup.is(c, file) ? PickedNup.descriptor(c, file)
                : ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    static String[] buildRows(Pack pack) throws IOException {
        if (!supports(pack))
            throw new IOException(Tx.s(R.string.nx_single_program));
        Profile known = Profile.of(pack.titleId);
        // A generated scan includes source-only NSOs such as rtld. The rewritten
        // modules must match the pack exactly, and the archive must match *all* sources.
        Map<String, String> builds = new TreeMap<>(BuildCheck.builds(pack));
        if (pack.modules.length == 0 || !builds.keySet().equals(new java.util.HashSet<>(Arrays.asList(pack.modules))))
            throw new IOException(Tx.s(R.string.nx_build_ids));
        if (known != null && known.generated) {
            if (pack.generatedKey() == null) throw new IOException(Tx.s(R.string.nx_build_ids));
            builds.putAll(pack.sourceBuilds);
        }
        return builds.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    private static Map<String, byte[]> markers(File game, Pack pack) throws IOException {
        Map<String, byte[]> markers = new LinkedHashMap<>();
        Profile profile = Profile.of(pack.titleId);
        if (profile == null || profile.romfsChecks.isEmpty()) return markers;
        String romfs = pack.romfsPath(game);
        if (romfs == null) throw new IOException(Tx.s(R.string.nx_build_ids));
        for (String row : profile.romfsChecks.split(";")) {
            String[] fields = row.split("\\|", -1);
            if (fields.length == 3 && !markers.containsKey(fields[0]))
                markers.put(fields[0], RomfsCheck.prefix(romfs, fields[0]));
        }
        return markers;
    }

    static void choose(Context c, Game g, Uri uri) throws IOException {
        if (!beginCheck()) throw new IOException(Tx.s(R.string.nx_checking));
        try {
            saveChoice(c, g, uri);
        } finally {
            endCheck();
        }
    }

    private static void saveChoice(Context c, Game g, Uri uri) throws IOException {
        File game = new File(g.gameDir);
        JSONObject selection;
        try (ParcelFileDescriptor fd = open(c, uri)) {
            selection = checked(g, game, fd);
        }
        remember(c, g, game, uri, selection);
    }

    private static JSONObject checked(Game g, File game, ParcelFileDescriptor fd) throws IOException {
        Pack pack = Pack.read(new File(g.packDir));
        if (!pack.titleId.equals(g.titleId)) throw new IOException(Tx.s(R.string.nx_build_ids));
        String[] builds = buildRows(pack);
        String version = pack.gameVersion(game);
        Map<String, byte[]> markers = markers(game, pack);
        try {
            long number = Long.parseLong(version);
            if (number < 0 || number > 0xffffffffL) throw new NumberFormatException(version);
            System.loadLibrary("nxarchive");
            String identity = validate(fd.getFd(), Long.parseUnsignedLong(g.titleId, 16), number, builds,
                    markers.keySet().toArray(new String[0]), markers.values().toArray(new byte[0][]));
            return new JSONObject().put("enabled", true).put("identity", identity).put("version", version)
                    .put("builds", String.join("\n", builds));
        } catch (NumberFormatException | JSONException e) {
            throw new IOException(Tx.s(R.string.nx_build_ids), e);
        }
    }

    static File archives(Context c) {
        return new File(AppStorage.root(c), "converted-nx");
    }

    private static File local(Context c, String name) throws IOException {
        if (!name.matches("[0-9a-f-]{36}\\.nx")) throw new IOException(Tx.s(R.string.nx_pick_again));
        return new File(archives(c), name);
    }

    static JSONObject checkConverted(Game g, File archive) throws IOException {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(archive, ParcelFileDescriptor.MODE_READ_ONLY)) {
            return checked(g, new File(g.gameDir), fd);
        }
    }

    static void useConverted(Context c, Game g, File archive, JSONObject next) throws IOException {
        File game = new File(g.gameDir);
        File published = local(c, UUID.randomUUID() + ".nx");
        try {
            next.put("local", published.getName());
        } catch (JSONException e) {
            throw new IOException(Tx.s(R.string.nx_pick_again), e);
        }
        JSONObject previous = read(c, g.titleId, game);
        Files.move(archive.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE);
        try {
            write(c, g.titleId, game, next);
        } catch (IOException e) {
            discardLocal(c, next);
            throw e;
        }
        discard(c, previous);
    }

    private static synchronized void remember(Context c, Game g, File game, Uri uri, JSONObject selection) throws IOException {
        if (Game.load(c).stream().noneMatch(x -> x.titleId.equals(g.titleId) && x.gameDir.equals(g.gameDir)))
            throw new IOException(Tx.s(R.string.nx_pick_again));
        JSONObject previous = read(c, g.titleId, game);
        ContentResolver resolver = c.getContentResolver();
        boolean hadGrant = resolver.getPersistedUriPermissions().stream().anyMatch(p -> uri.equals(p.getUri()) && p.isReadPermission());
        try {
            selection.put("uri", uri.toString());
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            write(c, g.titleId, game, selection);
        } catch (JSONException | SecurityException e) {
            if (!hadGrant) release(c, uri.toString());
            throw new IOException(Tx.s(R.string.nx_pick_again), e);
        } catch (IOException e) {
            if (!hadGrant) release(c, uri.toString());
            throw e;
        }
        if (previous != null && !uri.toString().equals(previous.optString("uri"))) discard(c, previous);
    }

    static synchronized void forget(Context c, Game g) {
        File game = new File(g.gameDir);
        try {
            JSONObject previous = read(c, g.titleId, game);
            settings(c, g.titleId, game).delete();
            discard(c, previous);
        } catch (IOException e) {
            android.util.Log.w("nxnative", "Could not remove the NX setting for " + g.titleId, e);
        }
    }

    private static void discard(Context c, JSONObject previous) {
        if (previous == null) return;
        discardLocal(c, previous);
        release(c, previous.optString("uri"));
    }

    private static void discardLocal(Context c, JSONObject data) {
        if (!data.has("local")) return;
        try {
            Files.deleteIfExists(local(c, data.optString("local")).toPath());
        } catch (IOException e) {
            android.util.Log.w("nxnative", "Could not remove the old converted NX archive", e);
        }
    }

    private static void release(Context c, String uri) {
        if (uri.isEmpty()) return;
        try {
            for (Game g : Game.load(c)) {
                File game = new File(g.gameDir);
                if (uri.equals(PickedNup.uriOf(c, game))) return;
                JSONObject other = read(c, g.titleId, game);
                if (other != null && uri.equals(other.optString("uri"))) return;
            }
            c.getContentResolver().releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (IOException | SecurityException e) {
            android.util.Log.w("nxnative", "Could not release an unused NX archive grant", e);
        }
    }

    static Selection selection(Context c, String title, File game, Pack pack) throws IOException {
        JSONObject data = read(c, title, game);
        if (data == null || !data.optBoolean("enabled")) return null;
        String identity = data.optString("identity");
        if (!identity.matches("[0-9a-f]{64}") || !pack.titleId.equals(title) ||
            !pack.gameVersion(game).equals(data.optString("version")) ||
            !String.join("\n", buildRows(pack)).equals(data.optString("builds")))
            throw new IOException(Tx.s(R.string.nx_pick_again));
        try {
            ParcelFileDescriptor fd = data.has("local")
                    ? ParcelFileDescriptor.open(local(c, data.getString("local")), ParcelFileDescriptor.MODE_READ_ONLY)
                    : open(c, Uri.parse(data.getString("uri")));
            return new Selection(fd, identity);
        } catch (IOException | JSONException | SecurityException e) {
            throw new IOException(Tx.s(R.string.nx_read_failed, e.getMessage()), e);
        }
    }

    private static ParcelFileDescriptor open(Context c, Uri uri) throws IOException {
        ParcelFileDescriptor fd = c.getContentResolver().openFileDescriptor(uri, "r");
        if (fd == null) throw new IOException(Tx.s(R.string.nx_file_missing));
        return fd;
    }

    static final class Selection implements AutoCloseable {
        private final ParcelFileDescriptor fd;
        private final String identity;

        Selection(ParcelFileDescriptor fd, String identity) {
            this.fd = fd;
            this.identity = identity;
        }

        String spec() {
            return "fd:" + fd.getFd() + "/game.nx:" + identity;
        }

        @Override public void close() throws IOException { fd.close(); }
    }

    private static native String validate(int fd, long title, long version, String[] builds, String[] paths,
                                          byte[][] prefixes) throws IOException;
}
