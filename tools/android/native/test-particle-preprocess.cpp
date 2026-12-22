// c++ -std=c++17 -I"$STS2_NATIVE_ROOT/godot/drivers/gles3/storage" test-particle-preprocess.cpp
#include "sts2_particle_preprocess.h"
#include <cassert>
#include <initializer_list>

struct Emitter {
    double lifetime = 400, pre_process_time = 400;
    int fixed_fps = 0, userdata_count = 0;
    bool emitting = true, one_shot = false, has_subemitter = false, trails_enabled = false, has_sdf_collision = false;
    double explosiveness = 0, interp_to_end = 0;
    bool fractional_delta = true;
    struct { bool any = false; bool is_empty() const { return !any; } } collisions{};
};

static int simulate(double lifetime, double time, int count) {
    auto batch = Sts2Preprocess::plan(Emitter{lifetime, time}, true, false);
    assert(batch.steps > 0 && batch.steps <= 60);
    assert(std::abs(batch.skipped_cycles * lifetime + batch.duration - time) < 1e-9);
    // Same half-open birth intervals as particles.glsl. A full cycle must
    // seed every index, including the one exactly at the wraparound.
    for (int i = 0; i < count; ++i) {
        float birth = float(i) / count;
        float previous = 0;
        int emitted = 0;
        for (int step = 1; step <= batch.steps; ++step) {
            float phase = Sts2Preprocess::phase(0, batch.duration, lifetime, step, batch.steps);
            emitted += phase > previous ? birth >= previous && birth < phase : birth >= previous || birth < phase;
            previous = phase;
        }
        assert(emitted == int(std::ceil((time / lifetime - batch.skipped_cycles) - double(i) / count - 1e-9)));
    }
    return batch.steps;
}

// Match Godot's inclusive fallback loop, including its floating-point endpoint.
// Compare each particle's last birth and age, not just the emitter's phase.
static int fixed(double lifetime, double time, int fps, int count) {
    Emitter p{lifetime, time, fps};
    const auto batch = Sts2Preprocess::plan(p, true, false);
    int ticks = 0;
    const double delta = 1.0 / (fps ? fps : 30);
    for (double todo = time; todo >= 0; todo -= delta) ++ticks;
    assert(batch.steps > 0 && batch.steps < ticks);
    assert(batch.steps + batch.skipped_frames == unsigned(ticks));
    assert(std::abs(batch.skipped_cycles * lifetime + batch.duration - ticks * delta) < 1e-9);
    for (int i = 0; i < count; ++i) {
        float birth = float(i) / count;
        auto age = [&](double duration, int steps) {
            float previous = 0, value = -1;
            for (int j = 1; j <= steps; ++j) {
                float phase = Sts2Preprocess::phase(0, duration, lifetime, j, steps);
                if (phase > previous ? birth >= previous && birth < phase : birth >= previous || birth < phase) {
                    value = (phase - birth + (phase < birth ? 1.f : 0.f)) * lifetime;
                } else if (value >= 0) {
                    value += duration / steps;
                }
                previous = phase;
            }
            return value;
        };
        assert(std::abs(age(batch.duration, batch.steps) - age(ticks * delta, ticks)) < 1e-4);
    }
    return batch.steps;
}

int main() {
    assert(2 * simulate(400, 400, 40) + simulate(5, 5, 200) <= 120);
    for (double time : {600., 400., 200., 120., 100., 22.74, 15.}) simulate(time, time, 120);
    simulate(8, 600.75, 128);
    simulate(8, 4, 64);
    // vfx_thought_bubble: Seg0..3 and InsideSmoke. speed_scale applies
    // only to normal frames; preprocessing is independent of it.
    int bubble = fixed(3, 1.5, 60, 96);
    for (int amount : {2, 12, 6, 6}) bubble += fixed(2, 1, 60, amount);
    assert(bubble == 101);
    fixed(2, 2, 0, 40);
    fixed(2, 2, 30, 40);
    fixed(0.1, 2, 30, 16);
    fixed(15, 22.74, 30, 10);
    fixed(0.7, 3, 60, 32);
    fixed(2, 0.5, 120, 50);
    auto unchanged = [](Emitter e) { assert(!Sts2Preprocess::plan(e, true, false).steps); };
    unchanged({2, 1.999, 0});
    unchanged({2, 1.999, 30});
    unchanged({2, 0.999, 60});
    unchanged({0.01, 1, 60});
    unchanged({1.5, 2, 30}); // Two-cycle sampling would save no passes.
    for (int fps : {0, 30, 60}) {
        const Emitter candidate{3, 3, fps};
        assert(!Sts2Preprocess::plan(candidate, false, false).steps);
        assert(!Sts2Preprocess::plan(candidate, true, true).steps);
        Emitter p = candidate; p.one_shot = true; unchanged(p);
        p = candidate; p.has_subemitter = true; unchanged(p);
        p = candidate; p.has_sdf_collision = true; unchanged(p);
        p = candidate; p.collisions.any = true; unchanged(p);
        p = candidate; p.trails_enabled = true; unchanged(p);
        p = candidate; p.emitting = false; unchanged(p);
        p = candidate; p.explosiveness = 0.1; unchanged(p);
        p = candidate; p.userdata_count = 1; unchanged(p);
        p = candidate; p.fractional_delta = false; unchanged(p);
        p = candidate; p.interp_to_end = 0.5; unchanged(p);
    }
}
