// Compile against the patched drivers/gles3/storage directory. The companion
// test-particle-draw.cpp checks GLES packing and interpolation at pixel level.
#include "sts2_particle_draw.h"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>

using Draw = Sts2ParticleDraw;

static void rotations() {
    assert(Draw::lifetime_split(1, 0.0) == 0);
    assert(Draw::lifetime_split(1, 0.99) == 0);
    for (int count : {2, 4, 24, 65}) {
        for (int i = 0; i < count; ++i) {
            const double phase = (i + 0.5) / count;
            assert(Draw::lifetime_split(count, phase) == uint32_t((i + 1) % count));
        }
    }
    assert(Draw::lifetime_split(4, std::nextafter(0.5, 0.0)) == 2);
    assert(Draw::lifetime_split(4, 0.5) == 3);
    assert(Draw::lifetime_split(4, 0.75) == 0);
    assert(Draw::lifetime_split(4, std::nextafter(1.0, 0.0)) == 0);
}

static void snapshots() {
    Draw draw;
    struct {
        int amount = 4, fixed_fps = 60, userdata_count = 0;
        bool interpolate = true, use_local_coords = true, trails_enabled = false, has_subemitter = false;
        bool has_sdf_collision = false, has_collision_cache = false, restart_request = false, clear = false, inactive = false;
        float interp_to_end = 0, request_process_time = 0;
        struct { bool is_empty() const { return true; } } collisions;
    } emitter;
    draw.stock = true;
    assert(draw.record(true) && !draw.begin(emitter, false, true));
    emitter.use_local_coords = false;
    assert(draw.record(true) && !draw.begin(emitter, true, true));
    emitter.use_local_coords = true;
    assert(draw.record(true) && !draw.begin(emitter, true, false));
    assert(draw.record(true));
    uint32_t front = 1, back = 2;
    int copies = 0;
    using Pose = std::array<int, 4>;
    Pose process = {1, 2, 3, 4}, buffers[3]{};
    auto pack = [&](uint32_t split) {
        ++copies;
        const unsigned first = split == Draw::INDEX_ORDER ? 0 : split;
        for (unsigned i = 0; i < process.size(); ++i) {
            buffers[front][i] = process[(first + i) % process.size()];
        }
        return true;
    };
    auto step = [&](bool advanced, uint32_t split) {
        assert(draw.begin(emitter, true, true));
        assert(draw.update(front, back, advanced, [&](float remainder) {
            assert(remainder == Draw::STORE_VELOCITY);
            return pack(split);
        }, split));
        assert(draw.record(true));
    };
    const uint32_t start = Draw::lifetime_split(4, 0.0);
    step(true, start);
    assert((buffers[back] == Pose{2, 3, 4, 1}));
    const uint32_t first = back;
    step(false, start);
    step(false, start);
    assert(back == first && copies == 1);

    // Same phase bucket after a tick or even a whole cycle is not the same pose.
    process[0] = 5;
    process[2] = 0;
    step(true, Draw::lifetime_split(4, 0.1));
    assert((copies == 2 && buffers[back] == Pose{2, 0, 4, 5}));
    step(true, Draw::lifetime_split(4, 0.8));
    assert(copies == 3 && buffers[back] == process);
    step(true, start);
    assert((copies == 4 && buffers[back] == Pose{2, 0, 4, 5}));

    // Sorting can change without a simulation tick.
    step(false, Draw::INDEX_ORDER);
    assert(copies == 5 && buffers[back] == process);
    step(false, Draw::lifetime_split(4, 0.25));
    const uint32_t submitted = back;
    const Pose expected = {0, 4, 5, 2};
    assert(copies == 6 && buffers[submitted] == expected);

    // A late material veto or reverse-history copy after a phase reset must
    // restore the saved order, without touching already recorded velocity draws.
    assert(!draw.record(false));
    auto restore = [&](float remainder) {
        assert(remainder == 1.f / 120);
        return pack(draw.velocity_split);
    };
    assert(draw.resolve(front, back, 1.f / 120, restore));
    assert(draw.resolve(front, back, 1.f / 120, restore));
    assert(copies == 7 && back != submitted && draw.velocity_buffer == submitted);
    assert(buffers[back] == expected && buffers[submitted] == expected);
    assert(!draw.record(true));
    assert(!draw.begin(emitter, true, true));
    assert(draw.record(true));
    step(false, start);
    assert((copies == 8 && buffers[back] == Pose{2, 0, 4, 5}));
}

int main() {
    rotations();
    snapshots();
    std::puts("PASS: particle lifetime rotation, display reuse, respawn, order changes and snapshot restoration.");
}
