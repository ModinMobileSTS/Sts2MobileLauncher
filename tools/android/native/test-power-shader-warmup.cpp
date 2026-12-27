// c++ -std=c++17 -I"$G" test-power-shader-warmup.cpp
#include "drivers/gles3/sts2_combat_warmup.h"
#include <cassert>
#include <initializer_list>

int main() {
    using namespace Sts2CombatWarmup;
    Sts2PowerSaving::enable_stock_layers();
    assert(!supported(false, true));
    Sts2PowerSaving::enable_textures();
    assert(!supported(false, true));
    Sts2PowerSaving::enable_stock_layers();
    assert(supported(false, true));
    assert(!supported(true, true));
    assert(!supported(false, false));
    Sts2PowerSaving::textures.store(false);
    assert(!supported(false, true));

    for (bool doom : { false, true }) {
        int samplers = doom ? 2 : 0;
        assert(plain_layout(true, false, false, 0, 0, samplers, doom));
        assert(!plain_layout(true, false, false, 0, 0, samplers, !doom));
        assert(!plain_layout(true, false, false, 16, 1, samplers, doom));
        assert(!plain_layout(true, false, false, 0, 1, samplers, doom));
        assert(!plain_layout(true, true, false, 0, 0, samplers, doom));
        assert(!plain_layout(true, false, true, 0, 0, samplers, doom));
        assert(!plain_layout(false, false, false, 0, 0, samplers, doom));
    }
}
