#include "platform/android/sts2_swap_pacer.h"

#include <cassert>

int main() {
	Sts2SwapPacer p;
	// No Java EGL handoff (Vulkan, setup, paused or failed swap).
	assert(!p.schedule(100000, 120, true));
	assert(p.after_swap(103000, true) == 0);
	assert(p.schedule(110000, 120, true));
	assert(p.after_swap(116000, true) == 2333);
	assert(p.available());
	assert(p.loading_budget(0, 120) == 2000);
	assert(p.loading_budget(3600, 120) == 566);
	assert(p.loading_budget(6500, 120) == 0);
	assert(p.loading_budget(6500, 24) == 2000); // stale deadline at cap change
	assert(p.maintenance_budget(2333) == 1833);
	assert(p.maintenance_budget(500) == 0);
	assert(p.maintenance_budget(32000) == 2000);
	assert(p.remaining(117900) == 433); // subtract work from sleep
	assert(p.remaining(118600) == 0);
	assert(p.after_swap(116000, true) == 0);
	// Small overshoot carries through, but a slow EGL swap never waits again.
	assert(p.schedule(118500, 120, true));
	assert(p.after_swap(121000, true) == 5666);
	assert(p.schedule(126700, 120, true));
	assert(p.after_swap(220000, true) == 0);
	assert(p.loading_budget(1000, 120) == 500);
	assert(p.schedule(221000, 120, true));
	assert(p.after_swap(224000, true) == 5333);
	assert(p.schedule(229400, 24, true));
	assert(p.after_swap(234000, true) == 37066);
	assert(p.schedule(271600, 120, true));
	assert(p.after_swap(274000, true) == 5933);
	assert(p.schedule(280000, 60, true));
	assert(p.after_swap(281000, false) == 0);
	assert(!p.available());
	assert(p.loading_budget(9000, 60) == 2000);
	assert(!p.schedule(283000, 60, true));
	assert(p.after_swap(284000, true) == 0);
	assert(!p.schedule(285000, 0, true));
	p.after_swap(286000, true);
	assert(!p.schedule(287000, 120, false));
	p.after_swap(288000, true);
	assert(p.schedule(289000, 120, true));
	assert(!p.schedule(290000, 120, true)); // skipped swap
	assert(p.after_swap(291000, true) == 0);
}
