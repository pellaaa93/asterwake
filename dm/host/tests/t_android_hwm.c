// The recent peak (dm/gfx/vk_android/vka_hwm.h): held for the window and the one after it, then it falls to what is noted since
#include <stdio.h>
#include "../../gfx/vk_android/vka_hwm.h"

static int fails;
#define CHECK(c, ...) do { if (!(c)) { fails++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

int main(void) {
    vkhw h = {{0, 0}, 1000};
    CHECK(vkhw_note(&h, 1000, 100, 50) == 50, "first note");
    CHECK(vkhw_note(&h, 1050, 100, 20) == 50, "a lower note in the same window keeps the peak");
    CHECK(vkhw_note(&h, 1120, 100, 10) == 50, "next window: the last window's peak still counts");
    CHECK(vkhw_note(&h, 1230, 100, 10) == 10, "two windows on: the old peak is gone");
    CHECK(vkhw_note(&h, 1240, 100, 70) == 70, "a higher note raises it at once");
    CHECK(vkhw_note(&h, 1600, 100, 5) == 5, "after a long quiet span nothing old is kept");
    const uint64_t mb = 1u << 20;
    for (unsigned peak = 0; peak <= 160; peak += 16)
        for (unsigned idle = 0; idle <= 160; idle += 16)
            for (unsigned size = 16; size <= 80; size += 16) {
                int usual = idle + size <= peak || (size <= 16 && idle + size <= 64);
                CHECK(vkhw_keep(idle * mb, size * mb, peak * mb, -1) == usual, "no override preserves the normal policy");
                CHECK(vkhw_keep(idle * mb, size * mb, peak * mb, 32) == (usual && idle + size <= 32), "32 MiB caps both the floor and the peak");
            }
    CHECK(!vkhw_keep(0, 16 * mb, 64 * mb, 0), "zero keeps no retired blocks");
    CHECK(vkhw_keep(0, 16 * mb, 0, 16), "one standard block fits exactly");
    CHECK(!vkhw_keep(0, 32 * mb, 0, 64), "a cap never extends the lifetime of an oversized block");
    printf("t_android_hwm: %s (%d failures)\n", fails ? "FAIL" : "ok", fails);
    return fails != 0;
}
