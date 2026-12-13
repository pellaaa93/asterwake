package dev.nxnative.android;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Random-access NCA3 section reader for one import. Positions are absolute within the NSP. */
final class NspCrypto extends Nup.Source {
    static final int MAX_KEY_FILE_SIZE = 1024 * 1024;
    private static final Pattern DERIVED = Pattern.compile("titlekek_[0-9a-f]{2}|key_area_key_(application|ocean|system)_[0-9a-f]{2}");
    private static final String[] AREAS = {"application", "ocean", "system"};
    private final Map<String, byte[]> keys;
    private static final Pattern RIGHTS = Pattern.compile("[0-9a-f]{32}");
    private final Map<String, byte[]> tickets = new HashMap<>();
    // TOC file records contain one offset. Give each bounded physical or decoded view a disjoint range.
    private final TreeMap<Long, View> views = new TreeMap<>();
    private long end;

    interface Reader { void read(long pos, byte[] b, int off, int n) throws IOException; }

    /** A range in a single storage layer. All offsets passed to the reader are relative to this range. */
    static final class View extends Nup.Source {
        private final Reader reader;
        View(long size, Reader reader) {
            super(null, size, "", null);
            this.reader = reader;
        }
        @Override void read(long pos, byte[] b, int off, int n) throws IOException {
            range(pos, n, size, "Section read");
            if (n != 0) reader.read(pos, b, off, n);
        }
        @Override public void close() {}  // The import owns the source descriptors.

        View slice(long pos, long length) throws IOException {
            range(pos, length, size, "Section slice");
            return new View(length, (p, b, o, n) -> read(pos + p, b, o, n));
        }
    }

    static void range(long pos, long length, long limit, String what) throws IOException {
        if (pos < 0 || length < 0 || pos > limit || length > limit - pos)
            throw new IOException(what + " is out of bounds");
    }

    long map(View view) throws IOException {
        if (views.size() >= 262144) throw new IOException("Too many NCA storage ranges");
        range(end, Math.max(1, view.size), Long.MAX_VALUE, "Import address space");
        long start = end;
        views.put(start, view);
        end += Math.max(1, view.size);
        return start;
    }

    NspCrypto(InputStream input) throws IOException {
        super(null, Long.MAX_VALUE, "", null);
        keys = input == null ? new HashMap<>() : readKeys(input, false);
    }

    void titleKeys(InputStream input) throws IOException {
        tickets.putAll(readKeys(input, true));
    }

    static void validateTitleKeys(InputStream input) throws IOException {
        Map<String, byte[]> values = readKeys(input, true);
        if (values.isEmpty()) throw new IOException("No rights IDs in title.keys");
        clearKeys(values);
    }

    static void validateKeys(InputStream input) throws IOException {
        Map<String, byte[]> keys = readKeys(input, false);
        boolean hasHeader = keys.containsKey("header_key");
        clearKeys(keys);
        if (!hasHeader) throw new IOException("The key file is missing header_key");
    }

    private static Map<String, byte[]> readKeys(InputStream input, boolean titles) throws IOException {
        Map<String, byte[]> keys = new HashMap<>();
        BufferedInputStream in = new BufferedInputStream(input);
        byte[] line = new byte[8192];
        try {
            int length = 0, total = 0;
            for (int c; (c = in.read()) >= 0;) {
                if (++total > MAX_KEY_FILE_SIZE) throw new IOException("The key file exceeds 1 MiB");
                if (c == '\n') {
                    parseKey(keys, line, length, titles);
                    length = 0;
                } else {
                    if (length == line.length) throw new IOException("A key-file line is too long");
                    line[length++] = (byte)c;
                }
            }
            parseKey(keys, line, length, titles);
            return keys;
        } catch (IOException e) {
            clearKeys(keys);
            throw e;
        } finally {
            Arrays.fill(line, (byte)0);
        }
    }

    private static void parseKey(Map<String, byte[]> keys, byte[] line, int length, boolean titles) throws IOException {
        int start = 0, equal = -1;
        for (int i = 0; i < length; i++) {
            if (line[i] == '#' || line[i] == ';') { length = i; break; }
            if (line[i] == '=' && equal < 0) equal = i;
        }
        if (equal < 0) {
            if (titles) {
                for (int i = 0; i < length; i++) if (!Character.isWhitespace(line[i]))
                    throw new IOException("Invalid title.keys entry: missing '='");
            }
            return;
        }
        while (start < equal && line[start] <= ' ') start++;
        String name = new String(line, start, equal - start, StandardCharsets.US_ASCII).trim().toLowerCase(Locale.ROOT);
        boolean header = name.equals("header_key");
        if (titles) {
            if (!RIGHTS.matcher(name).matches()) throw new IOException("Invalid rights ID in title.keys");
        } else if (!header && !DERIVED.matcher(name).matches()) return;
        int value = equal + 1;
        while (value < length && line[value] <= ' ') value++;
        while (length > value && line[length - 1] <= ' ') length--;
        int bytes = header ? 32 : 16;
        String label = titles ? "title.keys entry" : name;
        if (length - value != 2 * bytes) throw new IOException("Invalid length for " + label);
        byte[] key = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            int a = Character.digit(line[value++], 16), b = Character.digit(line[value++], 16);
            if ((a | b) < 0) {
                Arrays.fill(key, (byte)0);
                throw new IOException("Invalid hexadecimal key for " + label);
            }
            key[i] = (byte)(a * 16 + b);
        }
        byte[] old = keys.put(name, key);
        if (old != null) {
            boolean same = Arrays.equals(old, key);
            Arrays.fill(old, (byte)0);
            if (!same) throw new IOException("Conflicting key-file entries");
        }
    }

    static final class MissingKey extends IOException {
        private static final long serialVersionUID = 1L;
        MissingKey(String message) { super(message); }
    }

    private byte[] required(String name) throws IOException {
        byte[] value = keys.get(name);
        if (value == null) throw new MissingKey("The key file is missing " + name);
        return value;
    }

    private static String rightsId(byte[] bytes, int pos) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] result = new char[32];
        for (int i = 0; i < 16; i++) {
            int v = bytes[pos + i] & 255;
            result[2 * i] = hex[v >>> 4];
            result[2 * i + 1] = hex[v & 15];
        }
        return new String(result);
    }

    void ticket(long offset, long length) throws IOException {
        if (offset < 0 || length < 4 || offset > size - length) throw new IOException("Invalid ticket range");
        byte[] sig = new byte[4];
        read(offset, sig, 0, sig.length);
        int type = ByteBuffer.wrap(sig).order(ByteOrder.LITTLE_ENDIAN).getInt();
        int body;
        switch (type) {
            case 0x10000: case 0x10003: body = 0x240; break;
            case 0x10001: case 0x10004: body = 0x140; break;
            case 0x10002: case 0x10005: body = 0x80; break;
            case 0x10006: body = 0x40; break;
            default: throw new IOException("Unsupported ticket signature format");
        }
        byte[] data = new byte[0x180];
        if (length < body + data.length) throw new IOException("Truncated ticket");
        try {
            read(offset + body, data, 0, data.length);
            if (data[0x141] != 0) throw new IOException("Only common title-key tickets are supported");
            String id = rightsId(data, 0x160);
            byte[] value = Arrays.copyOfRange(data, 0x40, 0x50);
            byte[] old = tickets.put(id, value);
            if (old != null) {
                boolean matches = Arrays.equals(old, value);
                Arrays.fill(old, (byte)0);
                if (!matches) throw new IOException("Conflicting tickets for the same rights ID");
            }
        } finally {
            Arrays.fill(data, (byte)0);
        }
    }

    private static Cipher ecb(byte[] key, int offset, int mode) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, offset, 16, "AES"));
        return cipher;
    }

    private static boolean nca3(byte[] h) {
        return h[0x200] == 'N' && h[0x201] == 'C' && h[0x202] == 'A' && h[0x203] == '3';
    }

    byte[] header(long offset) throws IOException {
        byte[] h = new byte[0xc00];
        read(offset, h, 0, h.length);
        if (nca3(h)) return h;
        cryptHeader(h, Cipher.DECRYPT_MODE);
        if (!nca3(h)) throw new IOException("Incorrect header_key or unsupported NCA format (expected NCA3)");
        return h;
    }

    /** Some cartridge-to-NSP conversions clear the distribution byte but keep the original content IDs. */
    byte[] gameCardHeader(long offset) throws IOException {
        byte[] h = new byte[0xc00];
        read(offset, h, 0, h.length);
        if (nca3(h) || !keys.containsKey("header_key")) return null;
        cryptHeader(h, Cipher.DECRYPT_MODE);
        if (!nca3(h) || h[0x204] != 0) return null;
        h[0x204] = 1;
        cryptHeader(h, Cipher.ENCRYPT_MODE);
        return h;
    }

    private void cryptHeader(byte[] h, int mode) throws IOException {
        byte[] key = required("header_key");
        try {
            Cipher data = ecb(key, 0, mode);
            Cipher tweaks = ecb(key, 16, Cipher.ENCRYPT_MODE);
            // Six 512-byte XTS data units. NCA encodes the sector number in big-endian order.
            for (int s = 0; s < 6; s++) {
                byte[] unit = new byte[16];
                unit[15] = (byte)s;
                byte[] tweak = tweaks.doFinal(unit);
                for (int p = s * 512; p < (s + 1) * 512; p += 16) {
                    for (int i = 0; i < 16; i++) h[p+i] ^= tweak[i];
                    data.doFinal(h, p, 16, h, p);
                    int carry = 0;
                    for (int i = 0; i < 16; i++) {
                        h[p+i] ^= tweak[i];
                        int doubled = ((tweak[i] & 255) << 1) | carry;
                        tweak[i] = (byte)doubled;
                        carry = doubled >>> 8;
                    }
                    if (carry != 0) tweak[0] ^= (byte)0x87;
                }
                Arrays.fill(tweak, (byte)0);
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not process NCA header", e);
        }
    }

    static boolean nonzero(byte[] b, int off, int n) {
        for (int i = 0; i < n; i++) if (b[off + i] != 0) return true;
        return false;
    }

    private byte[] sectionKey(byte[] h) throws IOException, GeneralSecurityException {
        int generation = Math.max(h[0x206] & 255, h[0x220] & 255);
        String revision = String.format(Locale.ROOT, "%02x", Math.max(0, generation - 1));
        if (nonzero(h, 0x230, 16)) {
            byte[] wrapped = tickets.get(rightsId(h, 0x230));
            if (wrapped == null) throw new MissingKey("No matching ticket or title.keys entry. Import the title.keys file for this game.");
            return ecb(required("titlekek_" + revision), 0, Cipher.DECRYPT_MODE).doFinal(wrapped);
        }
        int area = h[0x207] & 255;
        if (area >= AREAS.length) throw new IOException("Unsupported NCA key area");
        byte[] key = required("key_area_key_" + AREAS[area] + "_" + revision);
        return ecb(key, 0, Cipher.DECRYPT_MODE).doFinal(h, 0x320, 16);
    }

    byte[] key(byte[] h, int mode) throws IOException {
        if (mode == 1) return null;
        if (mode != 3 && mode != 4) throw new IOException("Unsupported NCA encryption type " + mode);
        try {
            byte[] key = sectionKey(h);
            sectionKeys.add(key);
            return key;
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not decrypt NCA section key", e);
        }
    }
    private final java.util.List<byte[]> sectionKeys = new java.util.ArrayList<>();

    @Override void read(long pos, byte[] b, int off, int n) throws IOException {
        Map.Entry<Long, View> entry = views.floorEntry(pos);
        if (entry == null) throw new IOException("Invalid import offset");
        entry.getValue().read(pos - entry.getKey(), b, off, n);
    }

    static View decrypted(View physical, byte[] key, byte[] iv, long counterOffset) {
        if (key == null) return physical;
        return new View(physical.size, (p, b, o, n) -> {
            physical.read(p, b, o, n);
            ctr(key, iv, counterOffset + p, b, o, n);
        });
    }

    static void ctr(byte[] key, byte[] prefix, long relative, byte[] b, int off, int n) throws IOException {
        byte[] iv = Arrays.copyOf(prefix, 16);
        long counter = relative >>> 4;
        int skip = (int)(relative & 15);
        try {
            if (skip != 0) {
                // ECB encrypts the counter to produce the keystream for the partial first block.
                ByteBuffer.wrap(iv).putLong(8, counter++);
                byte[] stream = ecb(key, 0, Cipher.ENCRYPT_MODE).doFinal(iv);
                int first = Math.min(16 - skip, n);
                for (int i = 0; i < first; i++) b[off + i] ^= stream[skip + i];
                Arrays.fill(stream, (byte)0);
                n -= first;
                off += first;
            }
            if (n > 0) {
                ByteBuffer.wrap(iv).putLong(8, counter);
                Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
                ctr.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
                ctr.doFinal(b, off, n, b, off);
            }
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not decrypt NCA section", e);
        }
    }

    private static void clearKeys(Map<String, byte[]> keys) {
        for (byte[] value : keys.values()) Arrays.fill(value, (byte)0);
        keys.clear();
    }

    private void clear() {
        clearKeys(keys);
        for (byte[] value : tickets.values()) Arrays.fill(value, (byte)0);
        for (byte[] key : sectionKeys) Arrays.fill(key, (byte)0);
        tickets.clear();
        views.clear();
    }

    @Override public void close() { clear(); } // Underlying source remains owned by the importer.
}
