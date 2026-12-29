// Linked into the release-template regression executable, not the APK.
#include "core/config/engine.h"
#include "core/register_core_types.h"
#include "platform/android/os_android.h"
#include "core/io/file_access_memory.h"
#include "core/io/file_access_pack.h"
#include "modules/mono/csharp_script.h"

#include <cassert>
#include <cstdio>
#include <cstring>
#include <future>
#include <thread>

extern "C" GCHandleIntPtr godotsharp_internal_object_get_associated_gchandle(Object *);
extern "C" void godotsharp_internal_refcounted_disposed(Object *, GCHandleIntPtr, bool);

namespace {
using Entry = RBMap<Object *, CSharpScriptBinding>::Element;

void check_bindings() {
	GDMono runtime;
	CSharpLanguage language;
	RefCounted owner;
	auto &binding = static_cast<Entry *>(CSharpLanguage::get_instance_binding(&owner))->get();
	// Reference callbacks may see this entry before a managed constructor runs.
	assert(owner.reference() && !owner.unreference());
	assert(binding.owner == &owner && !binding.inited);

	// Exercise the real native handoff with opaque handle identities. No managed
	// runtime is started, so no token may be submitted to a managed callback.
	const GCHandleIntPtr first{ &owner }, second{ &language };
	binding.gchandle = MonoGCHandleData(first, gdmono::GCHandleType::WEAK_HANDLE);
	binding.inited = true;
	std::promise<void> snapshot, rebound;
	std::thread finalizer([&] {
		const auto handle = godotsharp_internal_object_get_associated_gchandle(&owner);
		assert(handle.value == first.value);
		snapshot.set_value();
		rebound.get_future().wait();
		godotsharp_internal_refcounted_disposed(&owner, handle, true);
	});
	snapshot.get_future().wait();
	assert(owner.reference()); // Native cache reacquired while Dispose reads Target.
	binding.detach();
	assert(binding.retired.size() == 1 && binding.retired.front()->get().get_intptr().value == first.value);
	assert(owner.reference()); // The replacement has its own managed reference.
	binding.gchandle = MonoGCHandleData(second, gdmono::GCHandleType::STRONG_HANDLE);
	binding.inited = true;
	rebound.set_value();
	finalizer.join();
	assert(binding.retired.is_empty() && !binding.dispose_readers && binding.inited);
	assert(CSharpLanguage::get_or_create_binding_handle(&owner, &first).value == second.value);
	assert(owner.get_reference_count() == 2);

	// The last native owner can leave during Dispose. The simulated wrapper
	// is detached before the reference callback, never after unreference().
	auto disposing = godotsharp_internal_object_get_associated_gchandle(&owner);
	assert(disposing.value == second.value);
	godotsharp_internal_refcounted_disposed(&owner, disposing, false);
	assert(!binding.inited && !binding.dispose_readers && owner.get_reference_count() == 1);
	assert(owner.unreference());
}

void check_pack_entries() {
	FileAccess::make_default<FileAccessMemory>(FileAccess::ACCESS_FILESYSTEM);
	FileAccess::make_default<FileAccessMemory>(FileAccess::ACCESS_RESOURCES);
	const String path = "res://test.bank";
	PackedData::PackedFile entry{};
	entry.pack = "/base.pck";
	entry.offset = 2;
	entry.size = 3;
	PackedSourcePCK source;
	Vector<uint8_t> bytes{ 1, 2, 3, 4, 5, 6 };
	FileAccessMemory::register_file(entry.pack, bytes);
	uint8_t buffer[8]{};
	{
		Ref<FileAccess> file = source.get_file(path, &entry);
		assert(file.is_valid() && file->get_buffer(buffer, sizeof(buffer)) == 3);
		assert(buffer[0] == 3 && buffer[2] == 5 && buffer[3] == 0 && file->eof_reached());
		file->seek(1);
		assert(file->get_buffer(buffer, 2) == 2 && buffer[0] == 4 && !file->eof_reached());
	}
	entry.size = 6; // Physical backing is shorter than the index.
	{
		Ref<FileAccess> file = source.get_file(path, &entry);
		assert(file->get_buffer(buffer, 6) == 4 && file->get_position() == 4 && file->eof_reached());
	}
	entry.pack = "/missing.pck";
	assert(source.get_file(path, &entry).is_null());
	entry.bundle = true;
	assert(source.get_file(path, &entry).is_null());
	FileAccessMemory::register_file(path, bytes);
	{
		Ref<FileAccess> file = source.get_file(path, &entry);
		assert(file.is_valid() && file->get_buffer(buffer, 6) == 6 && buffer[0] == 1);
	}
	FileAccessMemory::cleanup();
}
} // namespace

void check_runtime_lifetimes() {
	// FileAccessMemory and the C# language both register classes. Use the same
	// StringName, ObjectDB and Variant setup as Main::setup, without a JVM/UI.
	struct TestOS : OS_Android {
		TestOS() : OS_Android(nullptr, nullptr, false) { initialize(); }
		~TestOS() { finalize_core(); }
	} os;
	ErrorHandlerList errors;
	int missing = 0;
	errors.userdata = &missing;
	errors.errfunc = [](void *data, const char *function, const char *file, int line,
			const char *error, const char *message, bool, ErrorHandlerType type) {
		if (type == ERR_HANDLER_WARNING && std::strstr(file, "file_access_memory.cpp")) return;
		if (std::strstr(file, "file_access_memory.cpp") && !std::strcmp(function, "open_internal")) return;
		if (std::strstr(file, "file_access_pack.cpp") && !std::strcmp(function, "FileAccessPack")) {
			++*static_cast<int *>(data);
			return;
		}
		std::fprintf(stderr, "%s:%d %s: %s %s\n", file, line, function, error, message);
		std::abort();
	};
	add_error_handler(&errors);
	{
		Engine engine;
		register_core_types();
		check_bindings();
		check_pack_entries();
		assert(missing == 2);
	}
	unregister_core_types();
	remove_error_handler(&errors);
	std::puts("PASS: binding publication, concurrent replacement, explicit disposal and physical/sparse PCK failures");
}
