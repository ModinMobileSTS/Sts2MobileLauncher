// c++ -std=c++17 -I"$GODOT" -I"$GODOT/platform/android" test-window-lifecycle.cpp
#include "sts2_window_lifecycle.h"
#include "servers/rendering/sts2_frame_resources.h"

#include <array>
#include <cassert>
#include <set>

namespace Window = Sts2Window;
struct Size { int width, height; };
struct Surface { int *window; };
static void release(int *ref) {
	assert(*ref > 0);
	--*ref;
}

struct Host {
	int *window = nullptr;
	Size size{};
	bool running = false, restart_on_exit = false;
	void set_native_window(int *ref) { Window::adopt(window, ref, release); }
	void set_display_size(Size value) { size = value; }
	bool is_restart_on_exit_set() const { return restart_on_exit; }
	bool get_main_loop() const { return running; }
	void main_loop_end() { assert(running); running = false; }
	~Host() { assert(!running); set_native_window(nullptr); }
};

template <typename Display>
static void lost_context() {
	for (int phase : { int(STEP_SHOW_LOGO), int(STEP_STARTED), STEP_STARTED + 1 }) {
		SafeNumeric<int> step;
		Host *os = new Host;
		int acquisitions = 0, restarts = 0;
		auto acquire = [&]() -> int * { ++acquisitions; return nullptr; }; // EGL owns the surface.
		auto restart = [&] {
			++restarts;
			step.set(STEP_TERMINATED);
			bool handled = Window::shutdown(phase, os, [&] {
				assert(!os->running);
				// A Java callback can also arrive *during* shutdown.
				Window::resize<Display>(step, os, Size{ 1, 1 }, acquire, release);
				assert(os->size.width == 800);
				Window::new_context(step.get(), os, acquire, [] { assert(false); });
			});
			assert(handled == (phase == STEP_STARTED));
		};
		Window::new_context(step.get(), os, acquire, restart);
		Window::resize<Display>(step, os, Size{ 800, 600 }, acquire, release);
		assert(acquisitions == 1 && !restarts && os->size.width == 800);
		step.set(phase);
		os->running = phase > STEP_STARTED;
		os->restart_on_exit = phase == STEP_STARTED;
		Window::new_context(step.get(), os, acquire, restart);
		assert(!os && restarts == 1);
		Window::resize<Display>(step, os, Size{ 800, 600 }, acquire, release);
		assert(!Window::begin_frame(step.get(), restart));
		Window::new_context(step.get(), os, acquire, restart);
		assert(acquisitions == 1 && restarts == 1);
	}
	Host *early = new Host;
	assert(!Window::shutdown(STEP_SETUP, early, [] { assert(false); }));
	assert(!early);
}

// Faults are injected at the Android/Vulkan API boundaries. The production
// transactions decide which resources can be released, published or reused.
enum Fault { NONE, ABSENT, CREATE_WINDOW, INITIALIZE, CREATE_SCREEN, FREE_SCREEN };
struct Context {
	Fault fault = NONE;
	bool surface = false, device = false, screen = false;
	int vsync = 0;
	Size size{};
	Error window_create(int, const Surface *data) {
		assert(!surface && data->window && *data->window);
		if (fault == CREATE_WINDOW) return ERR_CANT_CREATE;
		surface = true;
		return OK;
	}
	bool surface_get_from_window(int) const { return surface; }
	void window_destroy(int) {
		assert(surface && !screen);
		surface = false;
		vsync = 0;
	}
	void window_set_size(int, int w, int h) { assert(surface); size = { w, h }; }
	void window_set_vsync_mode(int, int mode) { assert(surface); vsync = mode; }
	int window_get_vsync_mode(int) const { assert(surface); return vsync; }
	~Context() { assert(!surface && !device); }
};

struct Device {
	Context *owner = nullptr;
	bool current = false;
	Error initialize(Context *context, int) {
		assert(context->surface && !context->device);
		owner = context;
		owner->device = true;
		return owner->fault == INITIALIZE ? ERR_UNAVAILABLE : OK;
	}
	Error screen_create(int) {
		assert(owner->surface && !owner->screen && owner->fault != INITIALIZE);
		if (owner->fault == CREATE_SCREEN) return ERR_OUT_OF_MEMORY;
		owner->screen = true;
		return OK;
	}
	Error screen_free(int) {
		assert(owner->surface);
		if (!owner->screen) return FAILED;
		owner->screen = false;
		return OK;
	}
	void make_current() { current = true; }
	~Device() {
		assert(current && owner->device);
		owner->screen = owner->device = false;
	}
};

struct Display {
	static inline Display *live;
	Context *context = new Context;
	Device *device = nullptr;
	int notifications = 0;
	Display() { live = this; }
	static Display *get_singleton() { assert(live); return live; }
	Error reset_window(int *window, Size size) {
		return Window::create_screen(*context, device, 0, Surface{ window }, size, 1, [] { return new Device; });
	}
	void notify_surface_changed(int w, int h) {
		assert(context->screen && context->size.width == w && context->size.height == h);
		++notifications;
	}
	void close() {
		Window::destroy_screen(context, device, 0, [](auto *ptr) { delete ptr; });
		live = nullptr;
	}
};

static void initial_screen(Fault fault) {
	int refs = 1;
	Display display;
	display.context->fault = fault;
	Error result = display.reset_window(fault == ABSENT ? nullptr : &refs, { 600, 900 });
	assert(result == (fault == INITIALIZE ? ERR_UNAVAILABLE : fault == CREATE_SCREEN ? ERR_OUT_OF_MEMORY : ERR_CANT_CREATE));
	assert(!display.context->screen);
	assert(display.context->surface == (fault == INITIALIZE));
	assert(display.context->device == (fault == INITIALIZE || fault == CREATE_SCREEN));
	display.close();
}

static void replace_screen(Fault fault, int phase) {
	SafeNumeric<int> step;
	Host *os = new Host;
	int old = 0, replacement = 0, restarts = 0;
	auto acquire = [&] { ++old; return &old; };
	Window::new_context(step.get(), os, acquire, [] { assert(false); });
	Window::resize<Display>(step, os, Size{ 800, 600 }, acquire, release);
	assert(old == 1 && os->size.width == 800);
	Display display;
	assert(display.reset_window(os->window, os->size) == OK);
	Device *device = display.device;
	step.set(phase);
	os->running = phase > STEP_STARTED;
	display.context->vsync = 3;
	// A repeated fromSurface can give back the same address with a new reference.
	Window::resize<Display>(step, os, Size{ 810, 610 }, acquire, release);
	assert(old == 1 && display.notifications == 1 && display.context->vsync == 3);
	assert(display.device == device && os->size.width == 810);
	display.context->fault = fault;
	if (fault == FREE_SCREEN) display.context->screen = false;
	Window::resize<Display>(step, os, Size{ 900, 700 }, [&]() -> int * {
		if (fault == ABSENT) return nullptr;
		++replacement;
		return &replacement;
	}, release);
	assert(display.device == device && display.context->device);
	auto late_callbacks = [&] {
		auto forbidden = []() -> int * { assert(false); return nullptr; };
		Window::resize<Display>(step, os, Size{ 1, 1 }, forbidden, release);
		Window::new_context(step.get(), os, forbidden, [] { assert(false); });
	};
	auto stop = [&] {
		int before = step.get();
		step.set(STEP_TERMINATED);
		assert(!Window::shutdown(before, os, [&] {
			assert(!os->running);
			display.close();
			late_callbacks();
		}));
	};
	auto restart = [&] { ++restarts; stop(); };
	if (fault == NONE) {
		assert(old == 0 && replacement == 1 && os->window == &replacement);
		assert(display.notifications == 2 && os->size.width == 900 && display.context->vsync == 3);
		assert(Window::begin_frame(step.get(), restart) && !restarts);
		stop();
	} else {
		assert(step.get() == STEP_RESTART_PENDING && !restarts);
		assert(display.notifications == 1 && os->size.width == 810 && os->window == &old);
		assert(old == 1 && replacement == 0);
		assert(display.context->surface == (fault == ABSENT || fault == FREE_SCREEN));
		late_callbacks();
		assert(!Window::begin_frame(step.get(), restart));
	}
	assert(!os && !old && !replacement);
	late_callbacks();
	assert(!Window::begin_frame(step.get(), restart));
	assert(restarts == (fault != NONE));
}

static void partial_frames() {
	struct Frame {
		int command_pool = 0, timestamp_pool = 0, semaphore = 0, fence = 0;
		struct { std::array<int, 2> semaphores{}; } command_buffer_pool;
		std::array<int, 2> transfer_worker_semaphores{};
		std::set<int> swap_chains_to_present;
	};
	struct Driver {
		std::set<int> handles;
		void command_pool_free(int n) { assert(n == 1 && handles.erase(n)); }
		void timestamp_query_pool_free(int n) { assert(n == 4 && handles.erase(n)); }
		void fence_free(int n) { assert(n == 3 && handles.erase(n)); }
		void semaphore_free(int n) { assert((n == 2 || n >= 5) && handles.erase(n)); }
	};
	for (int count = 0; count <= 8; ++count) {
		Frame f;
		Driver driver;
		int *slots[] = { &f.command_pool, &f.semaphore, &f.fence, &f.timestamp_pool, &f.transfer_worker_semaphores[0],
			&f.transfer_worker_semaphores[1], &f.command_buffer_pool.semaphores[0], &f.command_buffer_pool.semaphores[1] };
		for (int i = 0; i < count; ++i) driver.handles.insert(*slots[i] = i + 1);
		Sts2FrameResources::release(driver, f);
		assert(driver.handles.empty());
	}
	Frame frames[3];
	frames[0].swap_chains_to_present = { 1, 2 };
	frames[2].swap_chains_to_present = { 2 };
	Sts2FrameResources::discard(frames, 2);
	assert(frames[0].swap_chains_to_present == std::set<int>{ 1 });
	assert(frames[2].swap_chains_to_present.empty());
}

int main() {
	lost_context<Display>();
	for (Fault fault : { ABSENT, CREATE_WINDOW, INITIALIZE, CREATE_SCREEN }) initial_screen(fault);
	for (Fault fault : { NONE, ABSENT, CREATE_WINDOW, CREATE_SCREEN, FREE_SCREEN }) {
		replace_screen(fault, STEP_SHOW_LOGO);
		replace_screen(fault, STEP_STARTED + 1);
	}
	partial_frames();
}
