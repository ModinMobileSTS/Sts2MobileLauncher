// c++ -std=c++17 -I"$STS2_NATIVE_ROOT/godot/platform/android" test-pck-read-batch.cpp
#include "sts2_pck_read.h"
#include <algorithm>
#include <cassert>
#include <cstdio>

int main() {
    using namespace Sts2Pck;
    // Slice starts at a non-zero PCK offset. GST2 and its version have already
    // been consumed. Keep the next payload byte out of this transaction.
    constexpr uint8_t data[] = {
        0xa5, 0xa5, 0xa5, 'G', 'S', 'T', '2', 1, 0, 0, 0,
        0x21, 0x03, 0, 0, 0x67, 0x05, 0, 0, 0, 0, 0x40, 0, 0xff, 0xff, 0xff, 0xff,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        2, 0, 0, 0, 0x23, 1, 0x56, 4, 3, 0, 0, 0, 5, 0, 0, 0, 0xdb,
    };
    constexpr uint64_t offset = 3, start = 8;
    constexpr uint32_t bytes = sizeof(TextureHeader);
    assert(fits(offset, 52, start, bytes));
    assert(!fits(offset, 51, start, bytes));
    assert(!fits(offset, 51, 52, bytes));
    assert(!fits(0, 52, start, bytes));
    assert(!fits(INT64_MAX - 51, 52, start, bytes));
    assert(!fits(UINT64_MAX - 3, 52, start, bytes));
    assert(!fits(offset, UINT64_MAX, UINT64_MAX - 2, bytes));
    assert(fits(INT64_MAX - 52, 52, start, bytes));

    FILE *file = std::tmpfile();
    assert(file && std::fwrite(data, 1, sizeof(data), file) == sizeof(data));
    for (uint32_t chunk : {bytes, 7u}) {
        assert(std::fseek(file, offset + start, SEEK_SET) == 0);
        uint64_t pos = start;
        TextureHeader header;
        unsigned reads = 0;
        assert(read_exact(pos, reinterpret_cast<uint8_t *>(&header), bytes, [&](uint8_t *dst, uint32_t count) {
            ++reads;
            return std::fread(dst, 1, std::min(count, chunk), file);
        }));
        assert(reads == (bytes + chunk - 1) / chunk);
        assert(header.width == 0x321 && header.height == 0x567);
        assert(header.flags == (1u << 22) && header.mipmap_limit == UINT32_MAX);
        assert(header.data_format == 2 && header.image_width == 0x123 && header.image_height == 0x456);
        assert(header.mipmaps == 3 && header.format == 5);
        assert(pos == 52 && std::ftell(file) == 55 && std::fgetc(file) == 0xdb);
    }
    // A short physical file must not be reported as a complete reserved block
    // or advance the logical position past the bytes actually consumed.
    assert(std::fseek(file, -17, SEEK_END) == 0);
    uint64_t pos = 100;
    uint8_t reserved[44];
    assert(!read_exact(pos, reserved, sizeof(reserved), [&](uint8_t *dst, uint32_t count) {
        return std::fread(dst, 1, count, file);
    }));
    assert(pos == 117 && std::feof(file));
    std::fclose(file);
}
