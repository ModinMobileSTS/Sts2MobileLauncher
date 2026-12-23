// cc -std=c11 -I"$STS2_NATIVE_ROOT/runtime/src/mono/mono/sgen" test-gc-schedule.c
#include "sts2-gc-schedule.h"
#include <assert.h>
#include <stdint.h>

int main(void) {
    // Values in MiB. On a 192 MiB surviving heap with 64 MiB allowance,
    // stop at the last eighth even if a nursery is larger than that.
    assert(!sts2_early_mark_due(248, 256, 224, 192, 12, 48));
    assert(sts2_early_mark_due(249, 256, 224, 192, 12, 48));
    assert(sts2_early_mark_due(256, 256, 224, 192, 12, 48));
    assert(!sts2_early_mark_due(257, 256, 224, 192, 12, 48));
    // Smaller nurseries cap the lead. Never eat into the minimum allowance.
    assert(!sts2_early_mark_due(252, 256, 224, 192, 4, 16));
    assert(sts2_early_mark_due(253, 256, 224, 192, 4, 16));
    assert(!sts2_early_mark_due(256, 256, 224, 192, 16, 64));
    assert(!sts2_early_mark_due(256, 257, 224, 192, 16, 64));
    assert(sts2_early_mark_due(257, 257, 224, 192, 16, 64));
    // No collection history, low yield, net growth or an exhausted budget.
    assert(!sts2_early_mark_due(16, 16, 0, 0, 4, 16));
    assert(!sts2_early_mark_due(255, 256, 195, 192, 4, 16));
    assert(sts2_early_mark_due(255, 256, 196, 192, 4, 16));
    assert(!sts2_early_mark_due(255, 256, 191, 192, 4, 16));
    assert(!sts2_early_mark_due(192, 192, 224, 192, 4, 16));
    assert(!sts2_early_mark_due(191, 191, 224, 192, 4, 16));
    assert(!sts2_early_mark_due(SIZE_MAX, 256, 224, 192, 4, 16));
}
