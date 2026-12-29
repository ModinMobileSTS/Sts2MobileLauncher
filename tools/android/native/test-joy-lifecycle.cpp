#include "core/templates/safe_refcount.h"

#include <atomic>
#include <cassert>
#include <future>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <tuple>
#include <vector>

// Use owned host strings at the JNI conversion boundary; dispatch into an
// event log instead of requiring a running Android VM and a Godot main loop.
using String = std::string;
#include "joy-lifecycle.inc"

using Event = std::tuple<int, bool, String>;
static std::vector<Event> events;

static void record(int device, bool connected, const String &name) {
	events.emplace_back(device, connected, name);
}

static void change(int device, bool connected, const String &name = {}) {
	sts2_joy_changed(device, connected, [&] {
		assert(connected);
		return name;
	}, record);
}

static void late_event() {
	assert(!sts2_dispatch_input_to_render_thread());
	sts2_joy_changed(0, true, []() -> String {
		assert(false && "read Java name after shutdown");
		return {};
	}, record);
	change(0, false);
}

int main() {
	// setup2 can fail after enumerating devices. A failed instance must
	// neither deliver callbacks nor retain names across its teardown.
	change(0, true, "Startup");
	step.set(STEP_TERMINATED);
	sts2_input_barrier();
	late_event();
	assert(events.empty());
	step.set(STEP_SETUP);
	sts2_input_ready(false, record);
	assert(events.empty() && !sts2_dispatch_input_to_render_thread());

	step.set(STEP_SETUP);
	assert(!sts2_dispatch_input_to_render_thread());
	String name = "Bluetooth";
	change(0, true, name);
	name.clear();
	change(1, true, "Old");
	change(2, true, "Removed");
	change(1, false);
	change(1, true, "USB");
	change(1, true, "USB renamed");
	change(2, false);
	change(3, true); // An empty device name is not a removal.
	assert(events.empty());

	// Race a UI removal against replay. It must be delivered after the
	// corresponding connection, never erased by the startup handoff.
	std::promise<void> replaying, removing;
	std::thread removal([&] {
		replaying.get_future().wait();
		removing.set_value();
		change(0, false);
	});
	sts2_input_ready(true, [&](int device, bool connected, const String &label) {
		if (device == 0) {
			replaying.set_value();
			removing.get_future().wait();
		}
		record(device, connected, label);
	});
	removal.join();
	assert(sts2_dispatch_input_to_render_thread());
	step.set(STEP_STARTED + 1);
	change(0, true, "Replacement");
	change(1, false);
	change(1, true, "USB renamed");
	const std::vector<Event> expected = {
		{ 0, true, "Bluetooth" }, { 1, true, "USB renamed" }, { 3, true, "" },
		{ 0, false, "" }, { 0, true, "Replacement" }, { 1, false, "" }, { 1, true, "USB renamed" }
	};
	assert(events == expected);

	// Hold a live dispatch across termination. Cleanup must not pass it,
	// and even an event arriving before the barrier must already be rejected.
	std::promise<void> entered, terminating;
	std::atomic<bool> finished{ false };
	std::thread ui([&] {
		sts2_joy_changed(1, false, [] { return String(); }, [&](int, bool, const String &) {
			entered.set_value();
			terminating.get_future().wait();
			late_event();
			finished = true;
		});
	});
	entered.get_future().wait();
	step.set(STEP_TERMINATED);
	terminating.set_value();
	sts2_input_barrier();
	assert(finished);
	ui.join();
	late_event();
	step.set(STEP_TERMINATED - 1); // Pending surface failure.
	late_event();
	assert(events == expected);
}
