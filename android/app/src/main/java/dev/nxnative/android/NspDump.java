package dev.nxnative.android;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

import dev.nxnative.android.NspCrypto.View;
import static dev.nxnative.android.Nsp.need;

/** Container selection and the lifetime of the original and reconstructed NCAs of one import. */
final class NspDump implements Closeable {
    interface BaseSource { File find(long application) throws IOException; }

    private final List<Closeable> opened = new ArrayList<>();
    private final File directory;
    private final BooleanSupplier stopped;
    private final LongConsumer progress;
    private long restoredBytes;

    private NspDump(File directory, BooleanSupplier stopped, LongConsumer progress) {
        this.directory = directory;
        this.stopped = stopped;
        this.progress = progress;
    }

    private View open(File file) throws IOException {
        Nup.Source source = Nup.source(file);
        opened.add(source);
        return new View(source.size, source::read);
    }

    private View restore(View compressed, Nsp.Ent entry) throws IOException {
        Path path = Files.createTempFile(directory.toPath(), ".ncz-", ".part");
        RandomAccessFile temp;
        try {
            temp = new RandomAccessFile(path.toFile(), "rw");
            opened.add(temp);
        } finally {
            Files.deleteIfExists(path); // The open descriptor survives. Process death releases the scratch space.
        }
        MessageDigest hash = Nup.sha256();
        long size = Ncz.restore(compressed, temp, hash, directory.getUsableSpace(), stopped, written -> {
            restoredBytes += written;
            progress.accept(restoredBytes);
        });
        entry.restoredHash = hash.digest();
        Nup.Source restored = new Nup.Source(temp.getChannel(), size, "", null);
        return new View(size, restored::read);
    }

    private List<Nsp.Ent> entries(View source, NspCrypto mapped, String name) throws IOException {
        List<Nsp.Ent> entries;
        byte[] magic = Nsp.rd(source, 0, 4, name);
        if (Nup.u32(magic, 0) == 0x30534650L) entries = Nsp.pfs(source, 0, source.size, name);
        else {
            byte[] header = Nsp.rd(source, 0x100, 0x40, "XCI header");
            need(Nup.u32(header, 0) == 0x44414548L, "Expected an NSP or XCI header");
            long root = Nup.u64(header, 0x30);
            need(root >= 0x140 && root <= source.size, "Invalid XCI root partition offset");
            long headerSize = Nup.u64(header, 0x38);
            Nsp.Ent secure = null;
            for (Nsp.Ent e : Nsp.fs0(source, root, source.size - root, headerSize, "XCI root", true)) {
                if (e.name.equals("secure")) {
                    need(secure == null, "Duplicate XCI secure partition");
                    secure = e;
                }
            }
            need(secure != null, "XCI has no secure partition");
            entries = Nsp.fs0(source, secure.off, secure.size, secure.size, "XCI secure partition", true);
        }
        Set<String> names = new HashSet<>();
        for (Nsp.Ent e : entries) {
            Nsp.checkStopped(stopped);
            View bytes = source.slice(e.off, e.size);
            if (e.name.endsWith(".ncz")) {
                bytes = restore(bytes, e);
                e.name = e.name.substring(0, e.name.length() - 1) + "a";
            }
            need(names.add(e.name), "Duplicate archive entry " + e.name);
            e.off = mapped.map(bytes);
            e.size = bytes.size;
            if (e.restoredHash != null)
                need(Nsp.matchesDigest(mapped, e, stopped, d -> e.name.startsWith(Nsp.hex(d, 0) + ".")),
                        e.name + ": reconstructed NCA content ID mismatch");
        }
        return entries;
    }

    static Nsp.Built convert(File input, InputStream prod, InputStream titles, BaseSource bases,
                             File output, BooleanSupplier cancelled, LongConsumer progress) throws IOException {
        try (NspDump dump = new NspDump(output.getAbsoluteFile().getParentFile(), cancelled, progress)) {
            View source = dump.open(input);
            try (NspCrypto crypto = new NspCrypto(prod)) {
                if (titles != null) crypto.titleKeys(titles);
                List<Nsp.Ent> entries = dump.entries(source, crypto, input.getName());
                Nsp.Built built;
                try {
                    built = Nsp.build0(crypto, input.getName(), entries, new NcaSections(), cancelled);
                } catch (Nsp.BaseNeeded missing) {
                    File file = bases.find(missing.application);
                    if (file == null) throw missing;
                    View original;
                    try { original = dump.open(file); }
                    catch (IOException e) {
                        missing.initCause(e);
                        throw missing;
                    }
                    List<Nsp.Ent> base = dump.entries(original, crypto, file.getName());
                    // Each archive has its own names. A shared content ID must identify identical bytes.
                    Map<String, Nsp.Ent> names = new HashMap<>();
                    for (Nsp.Ent e : entries) names.put(e.name, e);
                    for (Nsp.Ent e : base) {
                        e.requestedBase = missing.application;
                        Nsp.Ent other = names.get(e.name);
                        if (other == null) entries.add(e);
                        else if (e.name.endsWith(".nca") || e.name.endsWith(".tik"))
                            need(e.size == other.size && Arrays.equals(Nsp.digest(crypto, e, cancelled),
                                    Nsp.digest(crypto, other, cancelled)), "Conflicting base and update contents");
                    }
                    built = Nsp.build0(crypto, input.getName(), entries, new NcaSections(), cancelled);
                    built.baseSource = file;
                    built.externalApplication = missing.application;
                }
                Nsp.finish(crypto, built, output, cancelled, written -> progress.accept(dump.restoredBytes + written));
                return built;
            }
        }
    }

    @Override public void close() throws IOException {
        IOException last = null;
        for (Closeable c : opened) {
            try { c.close(); } catch (IOException e) { last = e; }
        }
        if (last != null) throw last;
    }
}
