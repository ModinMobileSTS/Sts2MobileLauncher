// c++ -std=c++17 -I"$STS2_NATIVE_ROOT/godot/platform/android" test-power-saving.cpp
#include "sts2_power_saving.h"
#include <cassert>
#include <cmath>

int main() {
    using namespace Sts2PowerSaving;
    constexpr auto room = U"res://images/rooms/hive/hive_00.png";
    assert(!reduce_texture(room, 2048, 1024));
    enable_textures();
    assert(reduce_texture(room, 2048, 1024));
    assert(reduce_texture(U"res://images/vfx/fog_sheet_1.png", 512, 512));
    assert(reduce_texture(U"res://images/events/room.png", 1024, 256));
    assert(!reduce_texture(room, 511, 512));
    assert(!reduce_texture(room, 4096, 64));
    for (auto path : {U"res://mods/images/rooms/r.png", U"res://images/rooms/../ui/a.png",
                      U"res://images/vfx/atlas.png", U"res://images/vfx/sandfall_mask.png",
                      U"res://images/atlases/card_atlas.png", U"res://images/packed/sprite_fonts/a.png",
                      U"res://images/ui/b.png", U"res://images/vfx/gradient.png"}) {
        assert(!reduce_texture(path, 2048, 2048));
    }
    // Each four high-refresh samples should smoothly span a single simulation tick.
    // Check the tick boundary too: neither stutter nor an extra advance at 120 Hz.
    for (double speed : {0.0, 0.5, 1.0, 2.0}) {
        constexpr double velocity = -120.0;
        for (int frame = 0; frame < 12; frame++) {
            double simulated = (frame / 4 + 1) * velocity * speed / 30.0;
            double displayed = simulated + velocity * position_offset(30, (frame % 4) / 120.0, speed);
            assert(std::abs(displayed - frame * velocity * speed / 120.0) < 1e-6);
        }
    }
    assert(position_offset(0, 0, 1) == 0);
}
