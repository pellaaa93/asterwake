"""Exercise reflected sampler words and descriptor selection on the host."""
import ast
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

GFX = Path(__file__).resolve().parents[2] / 'gfx'
VK = GFX / 'vk_android'
sys.path.insert(0, str(GFX / 'tools'))
import dmsh_abi as abi
import vk_android_spv as spv


def compile_fixture(directory, body, *sources):
    source = Path(directory) / 'fixture.c'
    exe = source.with_suffix('')
    source.write_text(body)
    subprocess.run(['cc', '-std=gnu11', '-Werror', '-fsanitize=address,undefined', '-I', VK,
                    '-I', GFX / 'nvn', '-I', GFX / 'nvn/include',
                    source, *sources, '-o', exe], check=True)
    return exe


def bindings():
    ns = {'abi': abi, 'spv': spv, 're': re, 'TEX_BASE': abi.C2_TEX, 'IMG_BASE': abi.C2_IMG,
          'IMG_SLOTS': abi.C2_IMG_SLOTS, 'SEPTEX_BASE': abi.C2_SEPTEX, 'SEPTEX_SLOT0': abi.SEPTEX_SLOT0,
          'SAMP_BASE': abi.C2_SAMP, 'POOL_SUFFIX': '_cb0_40000000', 'VK': {'BF_SAMP_RAW': 16}}
    for file, names in [('dmsh_build.py', ('decode_ubo_tex', 'decode_tex', 'const_sampler', 'c2_array')),
                        ('vk_android_build.py', ('classify', 'sampler_half'))]:
        tree = ast.parse((GFX / 'tools' / file).read_text())
        funcs = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name in names]
        exec(compile(ast.Module(funcs, []), file, 'exec'), ns)
    ns['NS'] = ns
    return ns['classify']


class RenderGates(unittest.TestCase):
    def test_deferred_handles(self):
        draw = (VK / 'vka_draw.c').read_text()
        fn = draw[draw.index('static void deferred_handles'):draw.index('int vka_state_op')]
        code = r"""
#include <assert.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include "nvn_obj.h"
#include "vka_bind.h"
static int fds[2], reads;
#include <pthread.h>
static int plat_load64(uint64_t *out, const uint64_t *src, uint64_t n) { (void)out, (void)src, (void)n; return -1; }   // (t_memload.c tests it)
static void load_hook(void) {}
static int plat_mem_read(uint64_t addr, void *dst, size_t n) {
    reads++;
    ssize_t got = write(fds[1], (const void *)(uintptr_t)addr, n);
    if (got > 0) assert(read(fds[0], dst, got) == got);
    return got == (ssize_t)n ? 0 : -1;
}
""" + fn + r"""
int main(void) {
    const uint64_t values[] = {0xbad1000000000003ull, 0xbad2000000100007ull, 0xbad3000000000009ull};
    size_t page = getpagesize();
    uint8_t *mem = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(mem != MAP_FAILED && !pipe(fds));
    p_bind_handles b = {.n=3, .src=(uintptr_t)(mem + page - 12)};
    memcpy((void *)(uintptr_t)b.src, values, sizeof values);   // second handle straddles the page boundary
    for (int partial = 0; partial <= 1; partial++) {
        if (partial) assert(!mprotect(mem + page, page, PROT_NONE));
        uint64_t h[] = {0, 0, 17};
        reads = 0; deferred_handles(&b, h, b.n);
        assert(h[0] == vka_direct_handle(3, 3) && h[1] == vka_direct_handle(0x100007, 0x100007));
        assert(h[2] == (partial ? 17 : vka_direct_handle(9, 9)) && reads == (partial ? 4 : 1));
    }
    assert(!munmap(mem, 2 * page)); close(fds[0]); close(fds[1]);
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run([compile_fixture(tmp, code)], check=True)

    def test_inline_sampler_extent(self):
        draw = (VK / 'vka_draw.c').read_text()
        cases = draw[draw.index('    case OP_BIND_SAMP: case OP_BIND_IMG:'):draw.index('    case OP_STENCIL:')]
        code = r"""
#include <assert.h>
#include <limits.h>
#include <string.h>
#include "nvn_obj.h"
#include "vka_bind.h"
static struct { vka_bstate b; } state;
static int changes;
#define handles_changed(...) (++changes)
static void apply(int op, const void *a) {
    typeof(state) *d = &state;
    switch (op) {
""" + cases + r"""
    }
}
int main(void) {
    struct { op_hdr header; p_bind_handles b; } rec = {{OP_BIND_SAMP, sizeof rec}, {.n=32, .first=96}};
    rec.b.h[31] = 17;
    apply(OP_BIND_SAMP, &rec.b);
    assert(changes == 1 && state.b.samp[0][127] == 17);
    rec.b.first = 0; rec.b.n = 33;
    apply(OP_BIND_SAMP, &rec.b); assert(changes == 1);
    rec.b.n = 2; rec.header.size = sizeof(op_hdr) + offsetof(p_bind_handles, h) + 8;
    apply(OP_BIND_SAMP, &rec.b); apply(OP_BIND_IMG, &rec.b); assert(changes == 1);
    rec.b.n = 1; rec.b.h[0] = 19;
    apply(OP_BIND_SAMP, &rec.b); assert(changes == 2 && state.b.samp[0][0] == 19);
    rec.b.first = INT_MAX; apply(OP_BIND_SAMP, &rec.b); assert(changes == 2);
    op_hdr empty = {OP_BIND_SAMP, sizeof empty};
    apply(OP_BIND_SAMP, &empty + 1); assert(changes == 2);
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run([compile_fixture(tmp, code)], check=True)

    def test_saved_fragment_pools(self):
        draw = (VK / 'vka_draw.c').read_text()
        def section(start, end):
            a = draw.index(start)
            return draw[a:draw.index(end, a)]
        code = r"""
#include <assert.h>
#include <stdatomic.h>
#include <string.h>
#include "nvn_obj.h"
#include "vka_bind.h"
typedef struct { uint64_t key; } vka_shader;
typedef struct {
    vka_bstate b; uint64_t s_tex[8], s_ssbo[8]; ds_st ds; uint32_t st_vmask[2], st_wmask[2], st_ref[2];
    poly_st poly; p_poly_offset po; int depth_clamp; p_depth_bounds dbnd; color_st color;
    float alpha_ref; ms_st ms; chmask_st chmask;
} vka_dstate;
#define DM_GAME_MESH_PREPASS_CUT {{0, 0, 0, 1}}
#define VLOGQ(...) ((void)0)
uint64_t vka_frame(void) { return 4; }
static vka_shader *vka_shader_remap(vka_shader *s, uint64_t map) { return s; }
static void draw_body(vka_dstate *, const p_set_rt *, int, const p_scissor *, int, const p_draw *, const p_draw_idx *);
"""
        code += section('static const vka_dstate *prepass_colour;', 'static void drv_key(')
        code += section('typedef struct {\n    int pair; uint64_t ind, frame, seq;', '// The depth target')
        code += section('static int prepass_draw(', '// A task or mesh shader')
        code += r"""
static void draw_body(vka_dstate *d, const p_set_rt *rt, int has_rt, const p_scissor *sc, int has_sc,
                      const p_draw *dw, const p_draw_idx *di) {
    for (int st = 1; st <= 7; st += 6) {
        const vka_bstate *s = &stage_bindings(d, st)->b;
        dmsh_vk_entry e = {.bind_count=1};
        dmsh_vk_bind b = {.kind=DMSH_VK_KIND_TEX, .skind=DMSH_VK_KIND_SAMP_TEX};
        vka_res r;
        assert(vka_walk(s, st, &e, &b, 0, 0, NULL, NULL, &r, 1, NULL, NULL, 0) == 1);
        assert(r.tid == (st == 1 ? 257 : 1027) && r.sid == (st == 1 ? 514 : 2052));
    }
    g_sub_drawn = 1;
}
int main(void) {
    vka_dstate d = {0}; vka_shader fs = {1}; p_draw draw = {.ind=8};
    d.b.tex_base = 256; d.b.samp_base = 512;
    d.b.tex[1][0] = vka_direct_handle(1 | (2u << 20), 0);
    prepass_note(&d, 0, 8, &fs);
    d.b.tex_base = 1024; d.b.samp_base = 2048;
    d.b.tex[1][0] = d.b.tex[7][0] = vka_direct_handle(3 | (4u << 20), 0);
    assert(prepass_draw(&d, NULL, 0, NULL, 0, &draw, 0));
    assert(!prepass_colour && d.b.tex_base == 1024 && d.b.samp_base == 2048);
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run([compile_fixture(tmp, code, VK / 'vka_bind.c')], check=True)

    def test_uniform_sampler_word(self):
        classify = bindings()
        def record(desc, bank, handle):
            r = dict(name=f'fp_t_cb{bank}_{handle:08X}', desc=desc, count=2, id=1, binding=0, dim=None)
            return classify('ps', r, {}, None)
        bank, handle = 2 | 11 << 16, 2 << 28 | 8 << 14 | 0x5a
        combined = record(spv.VK_COMBINED, bank, handle)
        separate = record(spv.VK_SAMPLER, bank, handle)
        self.assertEqual((combined['kind'], combined['reg'], combined['off']), (abi.KIND_TEX_C2A, 128, 0x168))
        self.assertEqual(separate['soff'], 0x168)
        self.assertEqual((combined['skind'], combined['sreg'], combined['soff'], combined['flags']),
                         (abi.KIND_SAMP_UBO, 7, 32, 16))
        self.assertEqual((separate['kind'], separate['reg'], separate['off'], separate['flags']),
                         (abi.KIND_SAMP_UBO, 7, 32, 16))
        for desc, b, h in [(spv.VK_SAMPLED_IMAGE, bank, handle), (spv.VK_COMBINED, 2, handle),
                           (spv.VK_COMBINED, 2 | 18 << 16, handle), (spv.VK_COMBINED, bank, handle ^ 3 << 28)]:
            self.assertEqual(record(desc, b, h)['flags'], 0)
        with tempfile.TemporaryDirectory() as tmp:
            exe = compile_fixture(tmp, r"""
#include <assert.h>
#include <string.h>
#include "vka_bind.h"
static uint32_t words[16];
static unsigned reads;
static int read_word(void *ctx, uint64_t a, void *out, size_t n) {
    assert(a >= 1024 && a + n <= 1024 + sizeof words && n == 4);
    memcpy(out, (char *)words + a - 1024, n);
    reads++;
    return 1;
}
int main(void) {
    dmsh_vk_entry e = {.bind_count=1};
    dmsh_vk_bind b = {.kind=DMSH_VK_KIND_TEX_C2A, .reg=128, .off=0x168, .count=2, .flags=DMSH_VK_BF_SAMP_RAW,
                      .skind=DMSH_VK_KIND_SAMP_UBO, .sreg=7, .soff=32};
    vka_bstate s = {.samp_base=1024};
    s.ubo[1][7] = (vka_range){1024, sizeof words};
    s.tex[1][128] = vka_direct_handle(1u << 20 | 3, 3);
    s.tex[1][129] = vka_direct_handle(4u << 20 | 7, 7);
    vka_res out[2];
    words[8] = 5u << 20 | 2;
    words[10] = 7u << 20 | 42;
#define WALK assert(vka_walk(&s, 1, &e, &b, 0, 0, read_word, NULL, out, 2, NULL, NULL, 0) == 2)
    WALK;
    assert(out[0].tid == 3 && out[0].sid == 1027 && out[1].tid == 7 && out[1].sid == 1030 && reads == 1);
    vka_samp_raw = 0;
    WALK; assert(out[0].tid == 3 && !out[0].sid && !out[1].sid && reads == 1);
    b.flags = 0;
    WALK; assert(out[0].sid == 1029 && out[1].sid == 1031 && reads == 3);
    vka_samp_raw = 1; b.flags = DMSH_VK_BF_SAMP_RAW; b.kind = DMSH_VK_KIND_SAMP_UBO;
    b.reg = 7; b.off = 32; b.soff = 0x168;
    WALK; assert(out[0].sid == 1027 && out[1].sid == 1030 && reads == 4);
    b.soff = 0xffff; words[8] = 5u << 20;
    WALK; assert(!out[0].sid && !out[1].sid);
    words[8] |= 4095; WALK; assert(out[0].sid == 5119 && out[1].sid == 5119);
}
""", VK / 'vka_bind.c')
            subprocess.run([exe], check=True)


if __name__ == '__main__':
    unittest.main()
