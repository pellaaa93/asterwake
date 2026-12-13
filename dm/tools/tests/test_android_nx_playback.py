"""Exercise the Android NX input and pack identity checks with a file-picker stand-in."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


JAVA = Path(__file__).resolve().parents[3] / 'android/app/src/main/java/dev/nxnative/android'


class ConversionProgress(unittest.TestCase):
    @unittest.skipUnless(shutil.which('cc'), 'no C compiler')
    def test_frontend_progress_is_per_run_and_waits_for_verification(self):
        src = (Path(__file__).resolve().parents[3] / 'android/host/nxconvert_jni.c').read_text()
        self.assertIn('"--frontend"', src)
        counter = src[src.index('typedef struct {'):src.index('JNIEXPORT')]
        with tempfile.TemporaryDirectory() as tmp:
            test = Path(tmp) / 'progress.c'
            test.write_text(r'''
#include <assert.h>
#include <inttypes.h>
#include <stdatomic.h>
#include <stdio.h>
typedef struct nxformat_cancel nxformat_cancel;
''' + counter + r'''
int main(void) {
    Conversion a = {0}, b = {0};
    assert(!progress_line(&a, "PASS nx_bytes=500"));
    assert(progress_line(&a, "@PROGRESS\t0") && a.percent == 0);
    assert(progress_line(&a, "@TOTAL\t4294967296"));
    assert(progress_line(&a, "@TOTAL\t4294967296"));
    assert(progress_line(&a, "@PROGRESS\t2147483648") && a.percent == 25);
    assert(progress_line(&a, "@PROGRESS\t4294967296") && a.percent == 50);
    assert(progress_line(&a, "@TOTAL\t8589934592"));
    assert(progress_line(&a, "@PROGRESS\t4294967296") && a.percent == 50);
    assert(progress_line(&a, "@PROGRESS\t17179869184") && a.percent == 99);
    assert(progress_line(&a, "@PROGRESS\t17179869185") && a.percent == 99);
    assert(progress_line(&b, "@TOTAL\t100"));
    assert(progress_line(&b, "@PROGRESS\t3") && b.percent == 3);
}
''')
            subprocess.run(['cc', '-std=c11', '-Wall', '-Werror', 'progress.c', '-o', 'progress'],
                           cwd=tmp, check=True)
            subprocess.run(['./progress'], cwd=tmp, check=True)


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class Playback(unittest.TestCase):
    def test_advice_invalidates_on_source_update_and_pack_change(self):
        text = (JAVA / 'NxPlayback.java').read_text()
        stamp = text[text.index('    private static String adviceStamp('):]
        stamp = stamp[:stamp.index('\n    }') + 6]
        with tempfile.TemporaryDirectory() as tmp:
            test = Path(tmp) / 'Test.java'
            test.write_text('''
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
class Test {
    static class Nup {
        static boolean picker;
        static boolean picked(File f) {return picker;}
        static String extOf(String name) {return name.endsWith(".nup") ? ".nup" : null;}
        static Source source(File f) throws IOException {return new Source(f);}
        static class Source extends RandomAccessFile {
            String key = "same size and timestamp";
            Source(File f) throws IOException {super(f, "r");}
            void read(long at, byte[] buffer, int start, int count) throws IOException {
                if (at != 0 || count != 128) throw new AssertionError("read past header");
                readFully(buffer, start, count);
            }
        }
    }
    static class Pack {
        String titleId = "game", version = "1", romfsRel = "romfs", builds = "a", sourceBuilds = "b";
    }
''' + stamp + '''
    public static void main(String[] args) throws Exception {
        File game = new File("game.nup").getAbsoluteFile();
        Pack pack = new Pack();
        byte[] head = new byte[128];
        Files.write(game.toPath(), head);
        String first = adviceStamp(game, pack);
        Files.write(new File("unrelated.txt").toPath(), head);
        if (!first.equals(adviceStamp(game, pack))) throw new AssertionError("unchanged");
        head[24] = 1;
        Files.write(game.toPath(), head);
        String changed = adviceStamp(game, pack);
        if (first.equals(changed)) throw new AssertionError("index hash");
        pack.version = "2";
        String update = adviceStamp(game, pack);
        if (update.equals(changed)) throw new AssertionError("pack version");
        Files.write(new File("update.nup").toPath(), head);
        if (update.equals(adviceStamp(game, pack))) throw new AssertionError("adjacent update");
        Nup.picker = true;
        if (!update.equals(adviceStamp(game, pack))) throw new AssertionError("picker");
    }
}
''')
            subprocess.run(['javac', 'Test.java'], cwd=tmp, check=True)
            subprocess.run(['java', 'Test'], cwd=tmp, check=True)

    def test_source_switch_survives_return_to_original(self):
        launcher = (JAVA / 'MainActivity.java').read_text()
        card = launcher.split('void nxPlaybackCard(')[1].split('private void pickNx(')[0]
        self.assertIn('boolean saved = source != NxPlayback.Source.ORIGINAL', card)
        self.assertIn('boolean nx = source == NxPlayback.Source.NX', card)
        self.assertIn('new Ui.Segmented(', card)
        self.assertIn('NxPlayback.enable(this, g, index == 1)', card)
        self.assertNotIn('NxPlayback.forget', card)
        self.assertIn('R.string.nx_manage', card)
        self.assertIn('R.string.nx_convert_action', card.split('} else {')[1])
        self.assertNotIn('nx_convert_action', card.split('} else {')[0])
        manage = launcher.split('private void manageNx(')[1].split('private void confirmNxConversion(')[0]
        self.assertNotIn('nx_convert_action', manage)
        self.assertNotIn('confirmNxConversion', manage)
        settings = (JAVA / 'GameSettings.java').read_text()
        self.assertIn('playLabel(playNx)', settings)
        self.assertIn('playNx ? R.string.nx_play_archive : R.string.nx_play_original', settings)
        self.assertNotIn('Nup.isNup', card)
        self.assertLess(settings.index('a.nxPlaybackCard('), settings.index('long played = Prefs.playedMs('))

    def test_source_only_loader_and_picker(self):
        source = (JAVA / 'NxPlayback.java').read_text()
        methods = source[source.index('    private static boolean supports('):source.index('    private static Map<String, byte[]> markers(')]
        pack = (JAVA / 'Pack.java').read_text()
        key = pack[pack.index('    String generatedKey()'):]
        key = key[:key.index('\n    }') + 6]
        with tempfile.TemporaryDirectory() as tmp:
            test = Path(tmp) / 'Test.java'
            test.write_text('''
import java.io.*;
import java.util.*;
class Test {
    static class Context {}
    static class Game { String titleId = "g", gameDir = "placeholder.nup", packDir = "pack"; }
    static class Tx { static String s(int key) {return "invalid";} }
    static class R { static class string { static int nx_single_program, nx_build_ids; } }
    static class Profile {
        boolean generated = true;
        static Profile of(String id) { return new Profile(); }
        static String buildKey(long n, Map<String,String> m) {return "key";}
    }
    static class Nup { static final String EXT = ".nup"; }
    static class ParcelFileDescriptor {
        static int MODE_READ_ONLY;
        static ParcelFileDescriptor open(File f,int mode) {throw new AssertionError("opened the placeholder");}
    }
    static class PickedNup {
        static boolean is(Context c,File f) {return true;}
        static ParcelFileDescriptor descriptor(Context c,File f) {return new ParcelFileDescriptor();}
    }
    static class BuildCheck {
        static Map<String,String> builds(Pack p) {return Map.of("main","a","sdk","b");}
    }
    static class Pack {
        int program;
        String version = "0", titleId = "g", romfsProgram = "";
        String[] modules = {"main","sdk"};
        Map<String,String> sourceBuilds = new HashMap<>(Map.of("main","a","sdk","b","rtld","c"));
        static Pack read(File f) throws IOException {return new Pack();}
''' + key + '\n    }\n' + methods + '''
    public static void main(String[] args) throws Exception {
        Context c = new Context();
        Game g = new Game();
        if (!canConvert(c, g) || conversionInput(c,g)==null) throw new AssertionError();
        g.gameDir = "other.nsp";
        if (canConvert(c, g)) throw new AssertionError("NSP is not a converter input");
        g.gameDir = "placeholder.nup";
        g.titleId = "different";
        if (canConvert(c,g)) throw new AssertionError();
        Pack p = new Pack();
        if (!Arrays.equals(buildRows(p), new String[]{"main=a","rtld=c","sdk=b"})) throw new AssertionError();
        p.sourceBuilds.put("main", "different");
        try {buildRows(p); throw new AssertionError();} catch (IOException expected) {}
        p.sourceBuilds.remove("main");
        try {buildRows(p); throw new AssertionError();} catch (IOException expected) {}
        p = new Pack();
        p.program = 1;
        try {buildRows(p); throw new AssertionError();} catch (IOException expected) {}
    }
}
''')
            subprocess.run(['javac', 'Test.java'], cwd=tmp, check=True)
            subprocess.run(['java', 'Test'], cwd=tmp, check=True)
