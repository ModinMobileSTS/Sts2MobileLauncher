// c++ -std=c++17 -O2 -I"$G/platform/android" test-opensl-idle.cpp
#include "sts2_opensl_idle.h"
#include <algorithm>
#include <cassert>
#include <cstdio>

static int16_t stock(float v) {
    const int32_t n = int32_t(std::clamp(v, -1.f, 1.f) * 1048575.f);
    return int16_t((n * 2048) >> 16);
}

int main() {
    using namespace Sts2OpenSL;
    for (int i = -1350000; i <= 1350000; i++) {
        const float sample = i / 1048575.f;
        assert(to_s16(sample) == stock(sample));
    }
    assert(to_s16(-0.00001f) == -1 && to_s16(0.00001f) == 0);
    QuietOutput under_test;
    for (int i = 0; i < 87; ++i) under_test.mixed(true);
    assert(!under_test.can_pause());
    under_test.mixed(false); // A new tail must fully drain before another idle probe.
    for (int i = 0; i < 87; ++i) under_test.mixed(true);
    assert(!under_test.can_pause());
    under_test.mixed(true);
    assert(under_test.can_pause());
    under_test.reset(); // Focus/stream/callback wake, even with the device paused.
    assert(!under_test.can_pause());
    for (int i = 0; i < 96; ++i) under_test.mixed(true);
    assert(under_test.can_pause());
    under_test.mixed(false);
    assert(!under_test.can_pause());
    std::puts("PASS: OpenSL S16 equivalence including clipping, idle hysteresis and wake.");
}
