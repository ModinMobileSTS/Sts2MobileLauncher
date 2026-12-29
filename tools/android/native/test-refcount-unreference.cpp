// Link against the Android template's own objects with test-refcount-unreference.sh.
#include "core/object/script_language_extension.h"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <future>
#include <thread>

namespace {
// Pause the 2 -> 1 release before it takes the binding mutex. The 1 -> 0
// release can finish its callbacks, but must not yet authorize destruction.
struct Race {
	std::promise<void> paused;
	std::promise<void> last_binding;
	std::promise<bool> result;
	std::future<bool> can_delete = result.get_future();
	std::atomic<int> scripts{ 0 };
	int bindings = 0; // Serialized by Godot's instance binding mutex.
	bool premature = false;
};

bool overlapping_releases() {
	Race race;
	GDExtensionScriptInstanceInfo3 info{};
	info.refcount_decremented_func = [](void *data) -> GDExtensionBool {
		auto &r = *static_cast<Race *>(data);
		if (++r.scripts == 1) {
			r.paused.set_value();
			r.last_binding.get_future().wait();
			// Only start the observation window once the other thread has
			// actually reached its binding callback, not when it was spawned.
			r.premature = r.can_delete.wait_for(std::chrono::milliseconds(100)) == std::future_status::ready;
		}
		return true;
	};
	GDExtensionInstanceBindingCallbacks callbacks{};
	callbacks.reference_callback = [](void *, void *data, GDExtensionBool) -> GDExtensionBool {
		auto &r = *static_cast<Race *>(data);
		if (++r.bindings == 1) {
			r.last_binding.set_value();
		}
		return true;
	};

	// Keep storage alive even on a broken build: observe permission to delete,
	// not an actual access to freed memory.
	RefCounted object;
	object.reference();
	auto *script = memnew(ScriptInstanceExtension);
	script->native_info = &info;
	script->instance = &race;
	object.set_script_instance(script);
	object.set_instance_binding(&race, &race, &callbacks);
	std::thread last([&] {
		race.paused.get_future().wait();
		race.result.set_value(object.unreference());
	});
	const bool first_can_delete = object.unreference();
	last.join();
	return !race.premature && !first_can_delete && race.can_delete.get() && race.scripts == 2 && race.bindings == 2;
}

bool concurrent_pairs() {
	constexpr int rounds = 4096;
	std::atomic<RefCounted *> slot{ nullptr };
	bool worker_can_delete = false;
	std::thread worker([&] {
		for (int i = 0; i < rounds; ++i) {
			RefCounted *object;
			while (!(object = slot.load())) {
				std::this_thread::yield();
			}
			worker_can_delete = object->unreference();
			slot.store(nullptr);
		}
	});
	bool valid = true;
	for (int i = 0; i < rounds; ++i) {
		RefCounted object;
		object.reference();
		slot.store(&object);
		const bool can_delete = object.unreference();
		while (slot.load()) {
			std::this_thread::yield();
		}
		valid &= can_delete != worker_can_delete && object.get_reference_count() == 0;
	}
	worker.join();
	return valid;
}

bool binding_veto() {
	GDExtensionInstanceBindingCallbacks callbacks{};
	callbacks.reference_callback = [](void *, void *, GDExtensionBool) -> GDExtensionBool { return false; };
	RefCounted object;
	object.set_instance_binding(&object, &object, &callbacks);
	return !object.unreference();
}
} // namespace

void check_runtime_lifetimes();

int main() {
	if (!overlapping_releases()) {
		std::fprintf(stderr, "Last release did not wait for the other thread's callbacks\n");
		return 1;
	}
	if (!binding_veto()) {
		std::fprintf(stderr, "Binding veto did not prevent destruction\n");
		return 1;
	}
	if (!concurrent_pairs()) {
		std::fprintf(stderr, "Expected exactly one deletion per object\n");
		return 1;
	}
	std::puts("PASS: overlapping unreference callbacks, binding veto and 4096 paired releases");
	check_runtime_lifetimes();
}
