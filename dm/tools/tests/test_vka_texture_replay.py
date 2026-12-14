"""Exercise texture replay using host-controlled fence and descriptor operations."""
import subprocess
import tempfile
import unittest
from pathlib import Path


DM = Path(__file__).resolve().parents[2]


TEX = (DM / "gfx/vk_android/vka_tex.c").read_text()

def section(first, end):
    start = TEX.index(first)
    return TEX[start:TEX.index(end, start)]


def run_fixture(code, *sources, args=((),)):
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp) / "replay.c"
        source.write_text(code)
        exe = source.with_suffix("")
        subprocess.run(["cc", "-std=gnu11", "-Werror", "-fsanitize=address,undefined",
                        "-I", DM / "gfx/vk_android", "-I", DM / "gfx/nvn", "-I", DM / "gfx/nvn/include",
                        "-I", DM / "third_party/vulkan-headers/include",
                        source, *sources, "-o", exe], check=True)
        for argv in args:
            subprocess.run([exe, *argv], check=True)


class ReplayTextures(unittest.TestCase):
    def test_atlas_feedback(self):
        code = r"""
#include <assert.h>
#include "vka_poolslot.h"
#include <stdatomic.h>
static _Atomic uint32_t versions[4], *g_tver = versions;
enum { PFB_RING = 2 };
static vkps g_sv[1];
static struct { unsigned n; } g_pfb_r[PFB_RING];
static uint64_t now_ns(void) { return 20; }
"""
        code += section("enum { AO_POOL,", "static void atlas_start(")
        code += section("// DM_VK_ATLAS_OBSERVE.", "static void atlas_event(")
        code += section("static uint32_t atlas_ver(", "static void atlas_at(")
        run_fixture(code + r"""
int main(void) {
    atlas_image a[] = {{.serial=11}, {.serial=22}};
    g_ao.im = a; g_ao.n = 2; g_ao.start = 10; g_ao.end = 40;
    uint32_t bits = 1u << 3;
    g_pfb_r[0].n = g_pfb_r[1].n = sizeof bits;
    atlas_watch(3);
    vkps_put(g_sv, 3, &a[0], 11, NULL);
    atlas_feedback(0, &bits);  // pre-load copy
    assert(!a[0].first);
    atlas_capture(1);
    g_tver[3]++;
    vkps_put(g_sv, 3, &a[1], 22, NULL);  // ID reused before readback
    atlas_feedback(1, &bits);
    assert(a[0].count[AO_POOL] == 1 && a[0].read == 20 && a[0].first == 20);
    assert(!a[1].read && !a[1].first && g_ao.changed == 1);
    atlas_note(a + 1, AO_DIRECT, 40);
    assert(!a[1].first);
    vkps_free(g_sv);
    free(g_ao.slot);
}
""")

    def test_load_drain(self):
        code = r"""
#include <assert.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "vka_texlimit.h"
#define MB (1ull << 20)
#define VK_MAX_MEMORY_TYPES 32
typedef int VkCommandBuffer;
typedef struct { void *blk; int z; } mem;
typedef struct { mem m; int gpu_owned, nkids, refs, smap_n, is_video, holds;
                 uint64_t pfb_frame, last_frame, last_fence, bytes; } vka_img;
typedef struct { uint32_t runs, type; uint64_t used, room; int spare; } vka_imem_blkinfo;
static vktl_load g_img_load;
static _Atomic uint64_t g_stage_until;
static uint64_t g_load_end_ns, now = 1, fence = 9, done = 7, g_img_bytes, g_img_evict_b, g_img_evict_n;
static int g_slots_incomplete, g_nlive = 2, moves, fit, switch_on = 1;
static _Atomic int g_tgen;
static vka_img *g_live[10];
static int attempts;
static struct { int cap, drain_freed; } g_img_saver;
static int strong;
#define VKA_ENV(k, d) (!strcmp(k, "DM_VK_RAM_SAVER") ? strong : strcmp(k, "DM_VK_IMG_LOAD_DRAIN") ? (d) : switch_on)
#define now_ns() now
#define vka_rp_prep_fence() fence
#define vka_done() done
static uint64_t vka_imem_returns(uint64_t *p, uint64_t *i) { if (p) *p = 0; if (i) *i = 0; return 0; }
static uint64_t slack_bytes = 16*MB, used = 5*MB;
#define vka_imem_slack() slack_bytes
#define vka_imem_blk_info(m, b) (*(b) = (vka_imem_blkinfo){2, 0, used, 8*MB-used})
#define vka_imem_avoid(...) abort()
#define img_keep_frames_env() 300
#define dm_movie_playing() 0
#define img_movable(im) (!(im)->holds)
#define img_unmovable(im) 0
#define MV_NWHY 1
static const char *g_mv_why[] = {"held"};
#define load_reserve(e, n, dst, budget, stats, idle) (++attempts, assert((n) == 2), (dst)[0] = (e)[0].im, (dst)[1] = (e)[1].im, fit)
#define img_move(im, cb, dst) (assert((im) == (dst)), ++moves)
#define img_evict_(...) abort()
#define redirty_id(...) abort()
#define redirty_ids(...) abort()
#define prune_ids_gather(...) 0
#define vka_barrier(cb) assert(moves % 2 == 0)
#define VLOGQ(...) ((void)0)
"""
        code += section("typedef struct { vka_img *im; uint64_t last;", "} prune_ent;") + "} prune_ent;\n"
        code += section("typedef struct { uint32_t k, id; } rd_pair;", "static int rdp_cmp")
        code += section("typedef struct { const void *blk; vka_img *im;", "// Whether an image may")
        code += section("static void stage_update(", "static vktl_load g_img_load;")
        code += section("static int load_drain_tick(", "static void vka_tex_prune_locked(void) {")
        code += r"""
int main(void) {
    // One cold CPU and one GPU image, in a more than half full block below the normal cap.
    vka_img a = {.m.blk=&a, .bytes=2*MB, .last_frame=1}, b = {.m.blk=&a, .bytes=3*MB, .gpu_owned=1};
    g_live[0] = &a; g_live[1] = &b;
    strong = 2;
    vktl_load next = {.frame = 400, .made = 8*MB};
    stage_update(&next, 23*MB, now); assert(!vka_load_staging());
    stage_update(&next, 24*MB, now); assert(vka_load_staging() && !next.on);
    next.frame = 0; stage_update(&next, 24*MB, now);
    now += 2000000000; assert(vka_load_staging());
    next.frame = 480; stage_update(&next, 40*MB, now);
    now += 2000000000; assert(vka_load_staging());
    strong = 0; assert(!vka_load_staging());
    g_img_load.on = 1;
    switch_on = 0; img_drain_blocks(500, 1); assert(!g_load_drain.start);
    switch_on = 1; fit = 1; img_drain_blocks(501, 1); assert(g_load_drain.start && !moves);
    fence = 8; img_drain_blocks(502, 1); assert(!moves);  // 9 already started
    done = 9; fence = 10; fit = 0; img_drain_blocks(503, 1); assert(!moves);
    fit = 1; img_drain_blocks(506, 1); assert(moves == 2 && g_tgen == 1);
    g_img_load.on = 0; g_load_end_ns = now; stage_update(&g_img_load, 0, now); now += 2000000000;
    img_drain_blocks(507, 1); assert(g_load_drain.start && moves == 2 && g_stage_until > now);
    img_drain_blocks(509, 1); assert(moves == 4 && g_load_drain.copied == 10*MB);
    now += 1000000000; stage_update(&g_img_load, 0, now); img_drain_blocks(512, 1); assert(!g_load_drain.start && moves == 4 && !g_stage_until);
    strong = 2; slack_bytes = 96*MB;
    img_drain_blocks(600, 1); assert(moves == 4);   // oversized source
    used = MB; g_live[0]->bytes = g_live[1]->bytes = MB/2;
    g_img_load.frame = 605; img_drain_blocks(660, 1); assert(moves == 4);   // pending load
    g_img_load.frame = 0; g_slots_incomplete = 1;
    img_drain_blocks(720, 1); assert(moves == 4);
    g_slots_incomplete = 0; img_drain_blocks(780, 1); assert(moves == 6 && !g_load_drain.copied);
    img_drain_blocks(781, 1); assert(moves == 6);
    // Even two blocks that would fit together in the copy budget take two passes.
    used = MB / 2; a.bytes = b.bytes = MB / 4;
    vka_img c = a, d = b; c.m.blk = d.m.blk = &c;
    g_live[2] = &c; g_live[3] = &d; g_nlive = 4;
    img_drain_blocks(840, 1); assert(moves == 8);
    vka_img extra[6];
    for (int i = 0; i < 6; i++) {
        extra[i] = a; extra[i].m.blk = &extra[i & ~1]; g_live[i + 4] = &extra[i];
    }
    g_nlive = 10; attempts = fit = 0;
    img_drain_blocks(900, 1); assert(moves == 8 && attempts == 4);
}
"""
        run_fixture(code)

    def test_load_block_fit(self):
        vk = DM / "gfx/vk_android"
        mem = (vk / "vka_imgmem.c").read_text()
        def part(first, end):
            start = mem.index(first)
            return mem[start:mem.index(end, start)]
        code = r"""
#include <assert.h>
#include <pthread.h>
#include <vulkan/vulkan_core.h>
#include "vka_extents.h"
#include "vka_imgspare.h"
#include "vka_zshare.h"
static int saver = 2;
#define VKA_ENV(k,d) (!strcmp(k, "DM_VK_RAM_SAVER") ? saver : (d))
#define VRED_ONCE(...) abort()
#define dedicated_free(m) abort()
static vkz_tab Z;
static struct { VkDevice dev; VkPhysicalDeviceProperties props; } V;
static void release(VkDevice dev, VkDeviceMemory dm, void *a) {}
static struct { typeof(&release) vkFreeMemory; } vk = {release};
"""
        code += next(line for line in (vk / "vka.h").read_text().splitlines() if "} vka_imem;" in line) + "\n"
        code += next(line for line in (vk / "vka.h").read_text().splitlines() if "VKA_PACK_IDLE" in line) + "\n"
        code += part("#define UNIT", "// Allocations made")
        code += part("static int take(", "// Recheck the driver")
        code += part("static void block_release(", "// For the stats line:")
        code += r"""
static iblock *block(void) {
    iblock *b = calloc(1, sizeof *b);
    b->dm = (VkDeviceMemory)b; b->next = g_blocks[0]; g_blocks[0] = b; S.blocks++;
    assert(vke_init(&b->free, 16)); return b;
}
static vka_imem run(iblock *b, int n, int align) {
    VkMemoryRequirements mr = {.size = n * UNIT}; vka_imem m = {0};
    assert(take(b, 0, n, align, &mr, &m)); return m;
}
int main(void) {
    V.props.limits.maxMemoryAllocationCount = UINT32_MAX;
    assert(BLOCK == 4ull << 20);
    saver = 0;
    assert(BLOCK == 4ull << 20);   // a live change must leave the existing unit counts alone
    iblock edge = {0};
    assert(vke_init(&edge.free, BLOCK / UNIT));
    vka_imem body = run(&edge, BLOCK / UNIT - 16, 16);
    vka_imem tail = run(&edge, 16, 16), over;
    assert(tail.off + tail.size == BLOCK && tail.off % 4096 == 0);
    assert(!take(&edge, 0, 1, 1, &(VkMemoryRequirements){.size = UNIT}, &over));
    assert(!give_run(&body) && !give_run(&tail) && vke_empty(&edge.free) && !S.runs);
    vke_fini(&edge.free);
    iblock *a = block(), *b = block();
    vka_imem x = run(a, 4, 1), y = run(a, 2, 4), dst[2] = {0};
    vka_imem p = run(b, 6, 1), q = run(b, 1, 1), r = run(b, 2, 1);
    const vka_imem *src[] = {&x, &y};
    // Seven free units, six needed, but alignment pushes the second past the end.
    assert(!vka_imem_plan(src, dst, 2));
    assert(!a->draining && b->free.used == 9 && S.runs == 5 && S.req_bytes == 15 * UNIT);
    assert(vka_imem_plan(src, dst, 2) == -1);
    vka_imem_free(&r);
    assert(vka_imem_plan(src, dst, 2) == 1 && dst[1].off == 12 * UNIT);
    vka_imem_finish(&x, dst, 2, 0);  // e.g. failed view creation
    assert(!a->draining && b->free.used == 7 && vka_imem_plan(src, dst, 2) == -1);
    vka_imem_free(&q);
    assert(vka_imem_plan(src, dst, 2) == 1);
    vka_imem_finish(&x, dst, 2, 1);
    vka_imem_free(&x); assert(avoided(a));
    vka_imem_free(&y); assert(!avoided(a) && S.blocks == 2);
    VkMemoryRequirements mr = {.size = 5 * UNIT};
    assert(place(NULL, 0, 0, 5, 1, &mr, &x) && x.blk == a);
    vka_imem_free(&x); vka_imem_free(&p); vka_imem_free(&dst[0]); vka_imem_free(&dst[1]);
    assert(S.blocks == 1 && S.freed == 1 && !S.runs);
    assert(S.returned == 4ull << 20);
    block_release(a);
}
"""
        run_fixture(code)

    def test_upload_batch_claims(self):
        code = r"""
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <sys/resource.h>
#include <unistd.h>
typedef int nvn_texdesc;
#define VKA_ENV(name, def) (def)
#define vka_fp_host(name) ((void)0)
#define pthread_setname_np(...) ((void)0)
#define now_ns() 0
#define touch_active() 0
#define getrusage(...) (-1)
static _Atomic uint64_t g_ra_helper_maj, g_ra_helper_min;
static _Atomic int visits[8];
#define nvn_deswizzle_rows(d, lv, ly, src, dst, pitch, y0, y1) (atomic_fetch_add(&visits[y0], 1), 0)
"""
        code += section("typedef struct { const nvn_texdesc *d; const uint8_t *src;", "static int upload_mt(")
        code += r"""
int main(void) {
    alarm(10);  // A missed completion wakeup must fail the test.
    up_part parts[8] = {0};
    for (unsigned i = 0; i < 8; i++) parts[i].y0 = i;
    for (int batch = 0; batch < 4000; batch++) {
        unsigned n = batch & 1 ? 2 : 8;
        int fail;
        assert(up_parallel(&parts[8 - n], n, &fail) && !fail);
        for (unsigned i = 0; i < 8; i++) assert(atomic_exchange(&visits[i], 0) == (i >= 8 - n));
    }
}
"""
        run_fixture(code)

    def test_strong_parked_map(self):
        code = r"""
#include <assert.h>
#include "vka_texlimit.h"
typedef struct { uint64_t size; } layout;
typedef struct { uint64_t *mem; layout L; } vka_img;
static struct park_ent { vka_img *im; uint64_t frame, stamp, sample; int keep, prot, sampled; } g_park[1];
static int g_npark = 1, dirty, tracked = 1, unmapped;
#define nvn_dirty_since(mem, size, stamp) (dirty)
#define nvn_dirty_span(mem, size) (tracked)
#define dm_guest_read_mapped(dst, addr, size) (*(dst) = *(uint64_t *)(addr), unmapped)
"""
        code += section("static int park_once_stale(", "static void park_expire(")
        code += r"""
int main(void) {
    uint64_t slot = 0;
    vka_img im = {&slot, {8}};
    g_park[0] = (struct park_ent){&im, 5, 7, 1, 2, 1, 1};
    dirty = 1;
    assert(!park_once_stale(&im, 100, 30));  // neighbouring write, zero slot
    slot = 1;
    assert(!park_once_stale(&im, 100, 30));  // unchanged pre-existing data on a dirty page
    slot = 2;
    tracked = 0;
    assert(!park_once_stale(&im, 100, 30));
    tracked = 1; unmapped = 1;
    assert(!park_once_stale(&im, 100, 30));
    unmapped = 0;
    assert(park_once_stale(&im, 100, 30));
    assert(!park_once_stale(&im, 100, 120));  // live increase to the ordinary window
    dirty = 0;
    assert(!park_once_stale(&im, 100, 30));  // old bytes
    dirty = 1;
    g_park[0].keep = 1;
    assert(!park_once_stale(&im, 100, 30));  // read after drawing
    g_park[0].keep = 0;
    assert(!park_once_stale(&im, 100, 30));
}
"""
        run_fixture(code)

    def test_gpu_prune_regret(self):
        code = r"""
#include <assert.h>
#include <stdatomic.h>
#include "vka_texlimit.h"
typedef struct vka_img {
    struct vka_img *par;
    const void *mem;
    struct { unsigned width, height, format; } d;
    uint64_t first_fence, wr_frame, gpu_first, gpu_until;
    unsigned gpu_again, gpu_pfb;
    _Atomic uint8_t gpu_history;
} vka_img;
#define VRED(...) ((void)0)
#define vka_frame() 42
#define vka_rp_fence() 100
PRODUCTION
int main(void) {
    vka_img im = {.mem=&im, .d={8, 8, 10}, .first_fence=95};
    uint64_t key = vktl_gone_key(im.mem, 8, 8, 10);
    gpu_gone(&im, 10, GPU_LOAD);
    im.gpu_again = gpu_take(key, 40, 1);
    assert(im.gpu_again == GPU_LOAD && !gpu_take(key, 40, 1));
    im.wr_frame = 42;  // bound only
    vka_img_read(&im);
    vka_img_read(&im);
    assert(g_gpu_regret == 1 && im.gpu_history && !im.gpu_again);
    gpu_gone(&im, 41, GPU_GATE);
    im.gpu_again = gpu_take(key, 42, 1);
    assert(im.gpu_again == GPU_GATE);
    vka_img_drawn(&im);
    vka_img_read(&im);
    gpu_read(&im, 39, 94);  // before this incarnation
    gpu_read(&im, 42, 100);
    assert(!im.gpu_again && g_gpu_regret == 1 && im.gpu_history);
    gpu_read(&im, 41, 98);  // feedback delayed past the redraw
    gpu_read(&im, 41, 98);
    assert(g_gpu_regret == 2 && g_gpu_evicted[GPU_GATE] == 1 && g_gpu_evicted[GPU_LOAD] == 1);
    gpu_gone(&im, 44, GPU_GATE);
    assert(!gpu_take(key, 45, 0) && !gpu_take(key, 46, 1));
}
"""
        run_fixture(code.replace("PRODUCTION", section("enum { GPU_LOAD =", "static uint64_t g_sup_keep")))

    def test_sampler_startup_policy(self):
        code = r"""
#include <assert.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan_core.h>
#include "nvn_obj.h"
static int switch_value, created;
#define VKA_ENV(name, def) switch_value
#define VRED_ONCE(...) ((void)0)
static struct { VkDevice dev; VkPhysicalDeviceProperties props; int minmax; } V;
static VkResult create(VkDevice d, const VkSamplerCreateInfo *ci, const VkAllocationCallbacks *a, VkSampler *s) {
    *s = (VkSampler)(uintptr_t)++created; return VK_SUCCESS;
}
static void destroy(VkDevice d, VkSampler s, const VkAllocationCallbacks *a) {}
static struct {
    PFN_vkCreateSampler vkCreateSampler;
    PFN_vkDestroySampler vkDestroySampler;
    PFN_vkUpdateDescriptorSets vkUpdateDescriptorSets;
} vk = {create, destroy, NULL};
static samp_par g_sreg[2];
static int *g_sdirty, g_nsd, g_sdcap;
static uint8_t *g_sdflag;
static uint32_t g_nsamp_slots;
"""
        code += section("typedef struct { samp_par p; VkSampler", "static VkSampler *g_sres")
        code += section("static VkSamplerAddressMode wrap(", "static VkComponentSwizzle")
        code += section("static void dirty(int **list, int *n, int *cap, uint8_t **flag, int nslots, int id) {",
                        "static void treg(")
        code += r"""
static int g_nsreg = 2;
static VkDescriptorSet g_set;
static VkSampler prepare(void) {
    enum { BATCH = 64 };
    VkWriteDescriptorSet w[BATCH]; VkDescriptorImageInfo ii[BATCH]; int nw = 0;
"""
        code += section("    for (int k = 0; k < g_nsd; k++)", "    if (nw) vk.vkUpdateDescriptorSets")
        code += r"""
    assert(nw <= 1 && (!nw || w[0].dstArrayElement == 1));
    return nw ? ii[0].sampler : VK_NULL_HANDLE;
}
"""
        code += section("void vka_bindless_init(void) {", "    if (!V.uab)") + "}\n"
        code += r"""
int main(int argc, char **argv) {
    switch_value = argc == 2;
    vka_bindless_init();
    switch_value = !switch_value;
    samp_par p = {0};
    V.props.limits.maxSamplerAllocationCount = 35;
    assert(!sampler_of(&p, 0));   // unresolved pair before bindless initialization
    g_nsamp_slots = 2;
    assert(sampler_of(&p, 0));
    g_sreg[1].lod_bias = 1;
    dirty(&g_sdirty, &g_nsd, &g_sdcap, &g_sdflag, 4096 * 4, 1);
    assert(prepare() == (VkSampler)(uintptr_t)2);
    g_sreg[1].lod_bias = 2;
    dirty(&g_sdirty, &g_nsd, &g_sdcap, &g_sdflag, 4096 * 4, 1);
    if (argc == 2) {
        assert(prepare() == (VkSampler)(uintptr_t)3);
        assert(sampler_of(&g_sreg[1], 0) == (VkSampler)(uintptr_t)3 && g_nsamp_legacy == 2);
        p.lod_bias = 3;
        assert(!sampler_of(&p, 1) && created == 3);
    } else {
        assert(!prepare() && created == 2);
    }
    assert(!prepare());
    free(g_samp); free(g_sdirty); free(g_sdflag);
}
"""
        run_fixture(code, args=((), ("expanded",)))

    def test_separate_sampler_formats(self):
        draw = (DM / "gfx/vk_android/vka_draw.c").read_text()
        start = draw.index("VkSampler vka_samp_view_rec(")
        stage = draw[start:draw.index("// Specialize the loop", start)]
        stage = stage[:stage.index("        case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:")] + stage[stage.index("        case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:"):]
        stage = stage[:stage.index("        case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:")] + stage[stage.index('        default: VRED_ONCE("descriptor type'):]
        code = r"""
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan_core.h>
#include "nvn_obj.h"
#include "vka_shlib.h"
#include "vka_bind.h"
typedef struct { uint64_t key; const vka_shlib *lib; const dmsh_vk_entry *e; } vka_shader;
typedef int vka_dstate, c0_at;
static struct { int null_desc, minmax, descriptor_join, replay_hot; } V;
static struct { int n; uint64_t ad[512]; uint8_t dim[512]; VkWriteDescriptorSet w[512];
                VkDescriptorBufferInfo bi[512]; VkDescriptorImageInfo ii[512]; } g_w;
static int g_prof, g_ps[6], g_skip_dev[1];
static pthread_mutex_t g_tmu = PTHREAD_MUTEX_INITIALIZER;
static _Atomic uint32_t *g_sver;
int vka_direct_pools = 1;
static int modules_read;
static const uint32_t module[] = {
    0x07230203, 0x10000, 0, 45, 0,
    4u<<16|71, 1, 33, 0,   4u<<16|71, 2, 33, 12,  // image array and scalar
    4u<<16|71, 3, 33, 13,  4u<<16|71, 4, 33, 14,  // sampler array and scalar
    4u<<16|71, 5, 33, 0,   4u<<16|71, 5, 34, 1,   // same binding number in the pool set
    4u<<16|71, 6, 33, 15,  4u<<16|71, 7, 33, 16,
    4u<<16|43, 20, 8, 1,
    5u<<16|65, 20, 22, 1, 30,  5u<<16|65, 20, 23, 3, 30,
    4u<<16|61, 20, 24, 22, 4u<<16|61, 20, 25, 23, 5u<<16|86, 20, 26, 24, 25,
    4u<<16|61, 20, 27, 2,  4u<<16|61, 20, 28, 4,  5u<<16|86, 20, 29, 27, 28,
    5u<<16|86, 20, 31, 24, 28,  // the scalar sampler can also sample any image array element
    5u<<16|65, 20, 32, 5, 30,   4u<<16|61, 20, 33, 32, 4u<<16|61, 20, 34, 6, 5u<<16|86, 20, 35, 33, 34,
    5u<<16|65, 20, 36, 1, 8,    4u<<16|61, 20, 37, 36, 4u<<16|61, 20, 38, 7, 5u<<16|86, 20, 39, 37, 38
};
const dmsh_vk_module *vka_shlib_module(const vka_shlib *l, const dmsh_vk_entry *e, int variant) {
    static dmsh_vk_module mod; return &mod;
}
uint32_t *vka_shlib_spirv(const vka_shlib *l, const dmsh_vk_module *m, size_t *bytes, char *err, size_t n) {
    uint32_t *w = malloc(sizeof module); memcpy(w, module, sizeof module);
    modules_read++; *bytes = sizeof module; return w;
}
#define SAMP_IDS 16384
#define VKA_ENV(name,def) (def)
#define VRED_ONCE(...) ((void)0)
#define VRED(...) ((void)0)
#define VLOGQ(...) ((void)0)
#define VKS_FEATURE 0
#define cntvct() 0
#define vka_img_samp_rec(...) 0
#define vka_tex_id_is_buffer(t) 0
#define vka_tbuf_image_view_format(...) VK_NULL_HANDLE
#define vka_tbuf_image_view(...) VK_NULL_HANDLE
#define vka_tex_sampled_view_rec(t,cb,dim,f) (*(f)=(VkFormat)(t),(VkImageView)(uintptr_t)1)
#define binding_view(...) ((VkImageView)(uintptr_t)1)
#define vka_tex_id_target(t) 0
#define vka_tex_id_can_cube(t) 0
#define vka_tex_id_desc(...) ((void)0)
#define class_note(...) ((void)0)
#define tex_peek(...) ((void)0)
#define placeholder(...) VK_NULL_HANDLE
#define placeholder_format(...) VK_FORMAT_UNDEFINED
#define LINEAR ((VkSampler)(uintptr_t)1)
#define NEAREST ((VkSampler)(uintptr_t)2)
#define vka_samp_id_rec(id) LINEAR
#define vka_samp_default() NEAREST
#define feats(f) ((f) == VK_FORMAT_R32_UINT ? 0u : VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT)
static const samp_par *direct_sampler(int id) {
    static const samp_par p = {.minf=NVN_MIN_FILTER_LINEAR,.magf=NVN_MAG_FILTER_LINEAR}; return &p;
}
#define sampler_of(p, expanded) ((p)->magf == NVN_MAG_FILTER_LINEAR ? LINEAR : NEAREST)
"""
        code += section("VkSampler vka_samp_view_rec(", "// The format of the same texel size") + stage
        code += r"""
int main(void) {
    vka_res r[] = {
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLER, .binding=13, .sid=1},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,.binding=0,.what=VKA_R_TEX,.tid=VK_FORMAT_R32_UINT},
        {.desc=VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,.binding=10,.what=VKA_R_TEX,.tid=VK_FORMAT_R8G8B8A8_UNORM,.sid=1},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLER,.binding=13,.elem=1,.sid=1},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,.binding=0,.elem=1,.what=VKA_R_TEX,.tid=VK_FORMAT_R8G8B8A8_UNORM},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,.binding=12,.what=VKA_R_TEX,.tid=VK_FORMAT_R8G8B8A8_UNORM},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLER,.binding=14,.sid=1},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLER,.binding=15,.sid=1},
        {.desc=VK_DESCRIPTOR_TYPE_SAMPLER,.binding=16,.sid=1}
    };
    dmsh_vk_entry entry = {0}; vka_shlib lib = {0}; vka_shader sh = {.e=&entry,.lib=&lib};
    vka_shader pool_shader = sh;
    int pool = 0;
#define WRITE(count, filter) do { g_w.n=0; assert(stage_write_descriptors(NULL, 1, pool ? &pool_shader : &sh, r, count, pool, NULL, filter)); } while (0)
    WRITE(3, 0); assert(g_w.ii[0].sampler == LINEAR);
    WRITE(3, 1); assert(g_w.ii[0].sampler == NEAREST && g_w.ii[2].sampler == LINEAR && !modules_read);
    WRITE(7, 1); assert(g_w.ii[0].sampler == NEAREST && g_w.ii[3].sampler == LINEAR && g_w.ii[6].sampler == NEAREST);
    r[4].tid = VK_FORMAT_R32_UINT; r[1].tid = VK_FORMAT_R8G8B8A8_UNORM;
    WRITE(7, 1); assert(g_w.ii[0].sampler == LINEAR && g_w.ii[3].sampler == NEAREST && g_w.ii[6].sampler == NEAREST);
    assert(modules_read == 1);
    pool = 1; WRITE(9, 1); assert(g_w.ii[7].sampler == LINEAR && g_w.ii[8].sampler == NEAREST);
    r[4].tid = VK_FORMAT_R8G8B8A8_UNORM; r[1].tid = VK_FORMAT_R32_UINT;
    WRITE(9, 1); assert(g_w.ii[0].sampler == NEAREST && g_w.ii[7].sampler == LINEAR && g_w.ii[8].sampler == LINEAR);
    assert(modules_read == 2);
}
"""
        run_fixture(code)

    def test_texture_copy_staging_allocation(self):
        hle = (DM / "gfx/nvn/hle_nvn.c").read_text()
        start = hle.index("int nvn_tex_mirror_t2t(")
        end = hle.index("\n}", start) + 2
        code = r"""
#include <assert.h>
#include <stdlib.h>
#include "nvn_obj.h"
#define malloc(n) NULL
#define nvn_deswizzle(...) (abort(), -1)
#define mirror_prepare(...) 0
#define write_region_bl(...) 0
"""
        code += hle[start:end]
        code += r"""
int main(void) {
    uint8_t src[64], dst[64];
    tex_t t = {.mem=src, .d={.target=NVN_TEXTURE_TARGET_2D, .format=NVN_FORMAT_RGBA8, .width=4, .height=4, .levels=1}};
    tex_t d = t; d.mem = dst;
    NVNcopyRegion r = {.width=4, .height=4, .depth=1};
    assert(nvn_tex_mirror_t2t(&t, 0, 0, &r, &d, 0, 0, &r) == -1);
}
"""
        run_fixture(code, DM / "gfx/nvn/nvn_tex.c")

    def test_buffer_image_numeric_class(self):
        tbuf = (DM / "gfx/vk_android/vka_tbuf.c").read_text()

        def part(first, end):
            start = tbuf.index(first)
            return tbuf[start:tbuf.index(end, start)]

        code = r"""
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <vulkan/vulkan_core.h>
#include "dmsh_abi_vk.h"
#define NIMG 2
#define vka_frame() 9u
#define tbuf_mode() 1
#define vka_tex_id_is_buffer(id) ((id) == 7)
#define vka_ub_overlaps(a,n) 0
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
typedef struct { struct { VkFormat view; } f; int format; unsigned elems; uint64_t addr, bytes; } tb_t;
static tb_t tex = {{VK_FORMAT_R32_UINT}, 13, 16, 0x1000, 64};
static int tb_of(int id, tb_t *t) { *t = tex; return id == 7; }
"""
        code += part("typedef struct { uint64_t addr, bytes, last, copied_frame;", "static void destroy_img")
        code += part("static int shape(", "static timg *img_make")
        code += part("int vka_tbuf_pending(", "void vka_tbuf_refresh(")
        code += part("VkImageView vka_tbuf_image_view_format(", "VkImageView vka_tbuf_image_view(")
        code += r"""
int main(void) {
    int dims[] = {1, 1 | DMSH_VK_DIM_UINT, 1 | DMSH_VK_DIM_SINT};
    assert(vka_tbuf_pending(7, 1));
    g_i[0] = (timg){.addr=tex.addr, .bytes=tex.bytes, .elems=tex.elems, .format=tex.format,
                    .is2d=1, .copied_frame=vka_frame(), .v=(VkImageView)(uintptr_t)3};
    g_ni = 1;
    for (unsigned i = 0; i < sizeof dims / sizeof *dims; i++) {
        VkFormat fmt;
        assert(!vka_tbuf_pending(7, dims[i]));
        assert(vka_tbuf_image_view_format(7, dims[i], &fmt) == g_i[0].v && fmt == VK_FORMAT_R32_UINT);
    }
    assert(vka_tbuf_pending(7, 0));
    vka_tbuf_wrote(tex.addr + tex.bytes, 4); assert(!vka_tbuf_pending(7, 1));
    vka_tbuf_wrote(tex.addr + 4, 4); assert(vka_tbuf_pending(7, dims[1]));
    tex.format++; assert(!vka_tbuf_image_view_format(7, dims[1], NULL));
}
"""
        run_fixture(code)

    def test_rotating_direct_pools(self):
        code = r"""
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan_core.h>
#include "nvn_obj.h"
#include "vka_bind.h"
static pthread_mutex_t g_tmu = PTHREAD_MUTEX_INITIALIZER;
static int *g_tdirty, g_ntd, g_tdcap, *g_sdirty, g_nsd, g_sdcap;
static uint8_t *g_tdflag, *g_sdflag;
static _Atomic uint32_t *g_tver, *g_sver;
static _Atomic uint8_t *g_tisbuf;
static samp_par *g_sreg;
static VkSampler *g_sres;
static int g_nsreg, g_nsres;
#define nvn_pool_live(...) 1
#define VKA_ENV(k,d) vka_direct_pools
#define idlog_id(id) 0
#define idlog_watch(s) ((void)0)
#define vka_atlas_on() 0
#define atlas_event(...) ((void)0)
#define VLOG(...) ((void)0)
#define VRED_ONCE(...) ((void)0)
"""
        code += section("typedef struct { tex_t t; view_t v; uint8_t has_v, img;", "static void mark_video_entries")
        code += section("static void dirty(int **list, int *n, int *cap, uint8_t **flag, int nslots, int id) {",
                        "void mtl_set_tex_pool_n")
        code += section("static int capture_id(", "int vka_cap_cpuw")
        hle = (DM / "gfx/nvn/hle_nvn.c").read_text()
        start = hle.index("static p_bind_handles *bind_handles(")
        code += r"""
#define __ANDROID__ 1
static p_bind_handles recorded;
static struct { int tex_base, samp_base; } pools = {TEX_IDS, SAMP_IDS};
#define CB(c) (&pools)
#define RECN(...) (&recorded)
#define LOG(...) ((void)0)
"""
        code += hle[start:hle.index("\n}", start) + 2]
        code += r"""
int main(void) {
    vka_bstate state = {0};
    dmsh_vk_entry shader = {.bind_count = 3};
    dmsh_vk_bind binds[] = {{.kind=DMSH_VK_KIND_TEX_C2A, .off=DMSH_C2_TEX, .skind=DMSH_VK_KIND_SAMP_C2A, .soff=DMSH_C2_SAMP},
                           {.kind=DMSH_VK_KIND_IMG}, {.kind=DMSH_VK_KIND_TEX, .skind=DMSH_VK_KIND_SAMP_TEX}};
    vka_res out[3];
    const uint32_t local = 7 | (2u << 20);
    uint64_t handle = (1ull << 32) | local;
    state.tex[1][0] = bind_handles(NULL, OP_BIND_TEX, 1, 0, 1, &handle)->h[0];
    assert(recorded.stage == (1 | VKA_LOCAL_STAGE) && state.tex[1][0] >> 32 == local);
    handle = 4u << 20; state.samp[1][0] = bind_handles(NULL, OP_BIND_SAMP, 1, 0, 1, &handle)->h[0];
    handle = 8; state.img[1][0] = bind_handles(NULL, OP_BIND_IMG, 1, 0, 1, &handle)->h[0];
    for (int pool = 0; pool < 3; pool++) {
        state.tex_base = pool * TEX_IDS;
        state.samp_base = pool * SAMP_IDS;
        tex_t texture = {.serial = 1u + pool}; texture.d.target = NVN_TEXTURE_TARGET_BUFFER;
        samp_par sampler = {.lod_bias = 1 + pool};
        mtl_reg_tex(state.tex_base + 7, &texture, NULL);
        mtl_reg_samp(state.samp_base + 6, &sampler);
        assert(vka_walk(&state, 1, &shader, binds, 0, 0, NULL, NULL, out, 3, NULL, NULL, 0) == 3);
        assert(out[0].tid == state.tex_base + 7 && out[0].sid == state.samp_base + 6);
        assert(out[1].tid == state.tex_base + 8 && out[2].tid == out[0].tid && out[2].sid == state.samp_base + 2);
        assert(vka_tex_id_is_buffer(out[0].tid) && direct_texture(out[0].tid)->t.serial == texture.serial);
        assert(direct_sampler(out[0].sid)->lod_bias == sampler.lod_bias);
        assert(g_high_tex.count == pool && g_high_samp.count == pool && g_ntreg == 1024 && g_nsreg == 256);
    }
    uint8_t driver[DMSH_DRV_SIZE]; uint32_t word;
    vka_drv_fill(&state, 1, 2, 1, driver); memcpy(&word, driver + DMSH_C2_TEX, sizeof word); assert(word == local);
    assert(!direct_texture(3 * TEX_IDS + 7) && !direct_sampler(3 * SAMP_IDS + 6));
    assert(g_high_tex.count == 2 && g_high_samp.count == 2);
    int actual, n; uint8_t hv, img; tex_t t; view_t v; samp_par sp;
    assert(vka_cap_treg(1, REG_PAGE + 7, &actual, &t, &v, &hv, &img, &n) && actual == 2 * TEX_IDS + 7 && n == 2 * REG_PAGE && t.serial == 3);
    assert(vka_cap_sreg(1, REG_PAGE + 6, &actual, &sp, &n) && actual == 2 * SAMP_IDS + 6 && n == 2 * REG_PAGE && sp.lod_bias == 3);
    actual = 2 * TEX_IDS + 7; t.serial = 4; mtl_reg_tex(actual, &t, NULL);
    assert(direct_texture(actual)->t.serial == 4 && g_high_tex.count == 2);
    vka_direct_pools = 0;
    assert(vka_walk(&state, 1, &shader, binds, 0, 0, NULL, NULL, out, 3, NULL, NULL, 0) == 3);
    assert(out[0].tid == 7 && out[0].sid == 7 && out[1].tid == 8);
    assert(!direct_texture(actual) && !direct_sampler(2 * SAMP_IDS + 6));
    vka_direct_pools = 1; assert(direct_texture(actual)->t.serial == 4);
    state.tex[1][0] = local; state.samp[1][0] = 4u << 20;
    assert(vka_walk(&state, 1, &shader, binds, 0, 0, NULL, NULL, out, 3, NULL, NULL, 0) == 3);
    assert(out[0].tid == 7 && out[0].sid == 6);
}
"""
        run_fixture(code, DM / "gfx/vk_android/vka_bind.c")


    def test_keep_windows_follow_out_of_ram(self):   # VKA_ENV keeps a call site's first value until a live env line, so a default that follows g_img_tight never changed (e8v, 484)
        import re
        nest = r'[^()]*(?:\([^()]*(?:\([^()]*\)[^()]*)*\)[^()]*)*'
        for key, default in re.findall(r'VKA_ENVF?\("([A-Z0-9_]+)",\s*(' + nest + r')\)', TEX):
            self.assertNotIn("g_img_tight", default, key)
        for key in ("DM_VK_IMG_KEEP_FRAMES", "DM_VK_RAM_SAVER_KEEP_FRAMES"):
            self.assertIn('vklr_keep_window(VKA_ENVF("%s", NAN)' % key, TEX)


if __name__ == "__main__":
    unittest.main()
