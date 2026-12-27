// c++ -std=c++17 -I$GODOT/scene/resources test-shader-variants-cpu.cpp -o /tmp/test-shader-variants-cpu
#include "sts2_turbulence_variant.h"
#include <cassert>

using namespace Sts2Turbulence;

int main() {
	constexpr unsigned rotating = DISABLE_Z | ROTATE_Y;
	constexpr unsigned both = SCALE | INFLUENCE;
	struct Layout {
		unsigned shape, textures;
		bool alpha;
	};
	// E.g. fake merchant vs Byrdonis nest (surface), Abyssal Baths vs
	// Dense Vegetation (box), Symbiote vs sandy impact (point).
	constexpr Layout pairs[] = {
		{ SURFACE, both, true }, { BOX, both, true }, { BOX, both, false },
		{ BOX, SCALE, false }, { POINT, both, true }, { POINT, SCALE, true },
	};
	for (const auto &layout : pairs) {
		auto flags = [&](unsigned input) {
			return canonical_flags(input, layout.shape, layout.textures, true, layout.alpha, false, false, false, false);
		};
		assert(flags(rotating) == flags(DISABLE_Z));
		assert(flags(rotating) == DISABLE_Z);
		assert(flags(ROTATE_Y) == ROTATE_Y); // 3D rotation is executable code.
		assert(flags(rotating | 1) == (rotating | 1)); // align_y
		assert(flags(rotating | 8) == (rotating | 8)); // damping_as_friction
	}

	// For every near miss the rotated member must keep its distinct bit.
	assert(canonical_flags(rotating, 1, both, true, true, false, false, false, false) == rotating);
	assert(canonical_flags(rotating, SURFACE, SCALE, true, true, false, false, false, false) == rotating);
	assert(canonical_flags(rotating, SURFACE, both, true, false, false, false, false, false) == rotating);
	assert(canonical_flags(rotating, BOX, both, false, true, false, false, false, false) == rotating);
	assert(canonical_flags(rotating, BOX, both, true, true, true, false, false, false) == rotating);
	assert(canonical_flags(rotating, BOX, both, true, true, false, true, false, false) == rotating);
	assert(canonical_flags(rotating, BOX, both, true, true, false, false, true, false) == rotating);
	assert(canonical_flags(rotating, BOX, both, true, true, false, false, false, true) == rotating);
	// Add a sampler, or replace one without changing the count.
	assert(canonical_flags(rotating, POINT, both | 4, true, true, false, false, false, false) == rotating);
	assert(canonical_flags(rotating, POINT, SCALE | 4, true, true, false, false, false, false) == rotating);
}
