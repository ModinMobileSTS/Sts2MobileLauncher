// c++ -std=c++17 -I"$GODOT/platform/android" -I"$GODOT/drivers/gles3/storage" test-cpu-particle-display.cpp
// Run alongside test-particle-draw.cpp (real GLES transform feedback and canvas).
#include "sts2_particle_display.h"
#include "sts2_particle_draw.h"
#include <array>
#include <cassert>
#include <cstdio>

namespace {
using Matrix = std::array<float, 6>;
using Key = Sts2ParticleDisplay::Key<Matrix>;
using Pack = Sts2ParticleDisplay::Pack;

struct Point {
    float x, y;
    float operator[](int i) const { return i ? y : x; }
    Point operator*(float f) const { return {x * f, y * f}; }
    void operator+=(Point p) { x += p.x; y += p.y; }
};

struct Particle {
    Point transform[3];
    Point velocity;
    bool active;
    double time;
};

void cpu_display() {
    Sts2ParticleDisplay::Cpu<Matrix, float> display;
    Key key{};
    key.transform = {1, 0, 0, 1, 100, 80};
    key.parent = 41;
    key.material = 123;
    key.texture = 456;
    assert(display.prepare(&key, 0) == Pack::FULL);
    // A second process callback without an intervening draw must not swallow
    // the first upload. Once submitted, repeated unchanged draws need none.
    assert(display.prepare(&key, 0) == Pack::KEEP && display.needs_upload());
    display.uploaded = true;
    for (int i = 0; i < 5; ++i) {
        assert(display.prepare(&key, 0) == Pack::KEEP && !display.needs_upload());
    }

    const Particle particles[] = {
        {{{1, 0}, {0, 1}, {30, 20}}, {8, -4}, true, 0.5},
        {{{1, 0}, {0, 1}, {80, 40}}, {100, 100}, true, 0}, // newborn
        {{{1, 0}, {0, 1}, {10, 10}}, {100, 200}, false, 1},
        {{{0, 2}, {-2, 0}, {40, 60}}, {-4, 12}, true, 0.75},
    };
    const int lifetime[] = {2, 3, 0, 1};
    for (const int *order : std::array<const int *, 2>{nullptr, lifetime}) {
        display.invalidate();
        assert(display.prepare(&key, 0) == Pack::FULL);
        std::array<float, 64> packed{};
        for (int i = 0; i < 4; ++i) {
            const auto &p = particles[order ? order[i] : i];
            if (p.active) {
                for (int k = 0; k < 2; ++k) {
                    packed[16 * i + k * 4] = p.transform[0][k];
                    packed[16 * i + k * 4 + 1] = p.transform[1][k];
                    packed[16 * i + k * 4 + 3] = p.transform[2][k];
                }
            }
            for (int k = 8; k < 16; ++k) packed[16 * i + k] = (16 * i + k) / 64.f;
        }
        const auto base = packed;
        for (float offset : {-0.125f, -0.0625f, 0.f}) {
            display.uploaded = true;
            assert(display.prepare(&key, offset) == Pack::POSITIONS && display.needs_upload());
            display.positions(packed.data(), particles, 4, order);
            auto expected = base;
            for (int i = 0; i < 4; ++i) {
                const auto &p = particles[order ? order[i] : i];
                if (p.active && p.time > 0) {
                    expected[16 * i + 3] += p.velocity.x * offset;
                    expected[16 * i + 7] += p.velocity.y * offset;
                }
            }
            assert(packed == expected);
        }
    }

    auto must_refresh = [&] {
        display.uploaded = true;
        assert(display.prepare(&key, 0) == Pack::FULL && display.needs_upload());
    };
    key.transform[4] += 1; must_refresh();
    ++key.material; must_refresh();
    ++key.texture; must_refresh();
    ++key.parent; must_refresh();
    ++key.light_mask; must_refresh();
    ++key.mode; must_refresh();
    ++key.columns; must_refresh();
    ++key.rows; must_refresh();
    key.loop = true; must_refresh();
    display.invalidate(); // restart, mutation or real simulation step
    must_refresh();
    assert(display.prepare(nullptr, 0) == Pack::FULL && display.needs_upload());
    must_refresh();
}

void gpu_display() {
    Sts2ParticleDisplay::Flipbook<Matrix> display;
    Key key{};
    int32_t block[] = {4, 1, 0, -1};
    assert(!key.grid(block, 12));
    assert(key.grid(block, sizeof(block)));
    Sts2ParticleDraw draw;
    unsigned front = 1, back = 2, copies = 0;
    auto copy = [&](float) { ++copies; return true; };
    auto record = [&](uint64_t canvas = 1, uint64_t process = 1) {
        return draw.record(display.observe(&key, canvas, process, false));
    };
    struct {
        int amount = 40, fixed_fps = 30, userdata_count = 0;
        bool interpolate = true, use_local_coords = true, trails_enabled = false, has_subemitter = false;
        bool has_sdf_collision = false, has_collision_cache = false, restart_request = false, clear = false, inactive = false;
        float interp_to_end = 0, request_process_time = 0;
        struct { bool is_empty() const { return true; } } collisions;
    } emitter;
    auto next = [&] {
        draw.stock = true;
        return draw.begin(emitter, true, true);
    };
    assert(!record()); // first ordinary draw establishes the key
    assert(!next());
    assert(record());
    assert(next() && draw.update(front, back, true, copy));
    assert(record());
    const unsigned saved = back;
    for (int i = 0; i < 6; ++i) {
        assert(next());
        block[3] = i; // UBO padding is immaterial
        assert(key.grid(block, sizeof(block)) && record());
        assert(draw.update(front, back, false, copy));
        assert(back == saved && copies == 1);
    }
    // Same simulation, different flipbook in a second draw. Resolve to the
    // spare buffer without overwriting the already submitted velocity draw.
    block[0] = 2;
    block[1] = 2;
    assert(key.grid(block, sizeof(block)) && !record());
    assert(draw.resolve(front, back, 0.01f, copy));
    assert(back != saved && draw.velocity_buffer == saved && copies == 2);
    assert(!record()); // later consumers cannot undo this frame's veto
    assert(!next());
    assert(record());
    assert(next() && draw.update(front, back, false, copy) && copies == 3);
    assert(record());
    assert(next() && draw.update(front, back, true, copy) && copies == 4); // new custom.z / respawn
    ++key.parent;
    assert(!record());
    next();
    assert(record());
    assert(!record(2, 1)); // same canvas RID, changed parameters
    next();
    assert(record(2, 1));
    assert(!record(2, 2)); // same process RID, changed parameters
    next();
    assert(record(2, 2));
    display.invalidate(draw);
    assert(!next());
    assert(!record(2, 2));
    assert(!next());
    assert(record(2, 2));
    assert(!draw.record(display.observe(nullptr, 0, 0, false))); // late light/custom shader
    next();
    assert(!record(2, 2));
    next();
    assert(record(2, 2));
    assert(!display.observe(nullptr, 0, 0, true)); // flipbook -> ordinary canvas
    assert(display.observe(nullptr, 0, 0, true));
    for (int k = 0; k < 3; ++k) {
        const auto old = block[k];
        block[k] = k == 2 ? 2 : 0;
        assert(!key.grid(block, sizeof(block)));
        block[k] = old;
    }
}
} // namespace

int main() {
    cpu_display();
    gpu_display();
    std::puts("PASS: stable particle display, projected positions, first-frame mutations and late canvas vetoes.");
}
