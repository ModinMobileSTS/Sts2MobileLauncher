// c++ -std=c++17 -I"$STS2_NATIVE_ROOT/godot/platform/android" test-pck-directory.cpp
#include "sts2_pck_directory.h"
#include "sts2_startup.h"
#include <algorithm>
#include <cassert>
#include <cstdlib>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

using Bytes = std::vector<uint8_t>;

static void check_directory(const Bytes &source, uint32_t chunk) {
	Bytes snapshot(source.size());
	uint32_t calls = 0;
	size_t pos = 0;
	assert(Sts2Pck::read_directory(snapshot.data(), snapshot.size(), [&](uint8_t *out, uint32_t size) {
		++calls;
		uint32_t n = std::min(size, chunk);
		assert(pos + n <= source.size());
		std::memcpy(out, &source[pos], n);
		pos += n;
		return n;
	}));
	assert(snapshot == source && calls == (source.size() + chunk - 1) / chunk);
}

static void check_stages() {
	char path[] = "/tmp/sts2-startup-XXXXXX";
	int fd = mkstemp(path);
	assert(fd >= 0);
	close(fd);
	assert(setenv("STS2_LAUNCH_LOG", path, 1) == 0);
	{
		Sts2Startup::Stage setup("godot_setup");
		Sts2Startup::Stage mount("pck_mount");
		mount.finish();
		Sts2Startup::Stage config("project_config");
		// Return without completing setup: keep both the in-flight marker and the error.
		std::ifstream during(path);
		std::string partial((std::istreambuf_iterator<char>(during)), {});
		assert(partial.find("stage=project_config begin\n") != std::string::npos);
		assert(partial.find("stage=godot_setup elapsed_us=") == std::string::npos);
	}
	assert(setenv("STS2_LAUNCH_LOG", "", 1) == 0);
	Sts2Startup::Stage disabled("disabled");
	disabled.finish();
	std::ifstream log(path);
	unlink(path);
	for (const char *expected : { "godot_setup begin", "pck_mount begin", "pck_mount elapsed_us=", "project_config begin", "project_config elapsed_us=", "godot_setup elapsed_us=" }) {
		std::string line;
		assert(std::getline(log, line) && line.find(std::string("stage=") + expected) == 0);
		if (line.find("elapsed_us=") != std::string::npos) {
			assert(line.find(line.find("pck_mount") != std::string::npos ? "result=ok" : "result=error") != std::string::npos);
		}
	}
	assert(log.peek() == EOF);
}

int main(int argc, char **argv) {
	using Sts2Pck::directory_size;
	using Sts2Pck::MAX_DIRECTORY_BYTES;
	constexpr uint64_t start = uint64_t(INT32_MAX) + 12345;
	assert(directory_size(start, start + 1024, start + 1024) == 1024); // V3 tail
	assert(directory_size(96, 192, start) == 96); // V2 excludes the file data
	assert(directory_size(start, start + MAX_DIRECTORY_BYTES, start + MAX_DIRECTORY_BYTES) == MAX_DIRECTORY_BYTES);
	assert(!directory_size(start, start + MAX_DIRECTORY_BYTES + 1, UINT64_MAX));
	assert(!directory_size(0, 1024, 1024));
	assert(!directory_size(start, 0, start));
	assert(!directory_size(start, start + 1, start));
	// Two paths with different padding, 64-bit offsets, encrypted entry and removal flags.
	Bytes data(4 + 40 + 4 + 40 + 8);
	data[0] = 2;
	data[4] = 4;
	data[8] = 'A';
	data[18] = 1;
	data[44] = 1;
	data[48] = 8;
	std::memcpy(&data[52], "B.tres", 6);
	data[92] = 2;
	for (uint32_t chunk : { 1u, 7u, 128u }) check_directory(data, chunk);
	Bytes snapshot(data.size());
	for (uint32_t cut = 0; cut < data.size(); ++cut) {
		// Both a shortened extent and a source that stops early must reject the whole index.
		auto read = [&](uint8_t *dst, uint32_t size) -> uint32_t {
			if (dst != snapshot.data()) return 0;
			std::memcpy(dst, data.data(), std::min(size, cut));
			return std::min(size, cut);
		};
		assert(!Sts2Pck::read_directory(snapshot.data(), cut, read));
		assert(!Sts2Pck::read_directory(snapshot.data(), snapshot.size(), read));
	}
	assert(!Sts2Pck::read_directory(snapshot.data(), snapshot.size(), [](uint8_t *, uint32_t) { return UINT64_MAX; }));
	for (size_t field : { 0, 4, 48 }) {
		assert(!Sts2Pck::read_directory(snapshot.data(), snapshot.size(), [&](uint8_t *out, uint32_t size) {
			std::memcpy(out, data.data(), size);
			std::memset(out + field, 0xff, 4);
			return size;
		}));
	}
	check_stages();
	if (argc == 2) {
		// Optional standalone V3 index, including its count. No game data in the test tree.
		std::ifstream input(argv[1], std::ios::binary);
		Bytes index((std::istreambuf_iterator<char>(input)), {});
		assert(index.size() >= 4 && index.size() <= Sts2Pck::MAX_DIRECTORY_BYTES);
		check_directory(index, Sts2Pck::MAX_DIRECTORY_BYTES);
		check_directory(index, 4093);
		std::printf("%zu bytes: one complete read or %zu short reads; indexed bytes identical\n", index.size(), (index.size() + 4092) / 4093);
	}
}
