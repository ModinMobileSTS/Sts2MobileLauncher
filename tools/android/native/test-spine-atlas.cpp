// c++ -std=c++17 -O2 -pthread -I"$STS2_NATIVE_ROOT/godot/platform/android" test-spine-atlas.cpp -o /tmp/test-spine-atlas
#include "sts2_spine_atlas.h"
#include <array>
#include <cassert>
#include <thread>

using namespace Sts2SpineAtlas;

static void test_scope() {
    constexpr Text imported = U"res://.godot/imported/hero.atlas-123.spatlas";
    constexpr Text mod = U"res://星盘/Workshop 42/hero.atlas";
    assert(!enabled(imported) && !enabled(mod));
    Sts2PowerSaving::enable_textures();
    assert(enabled(imported) && enabled(mod));
    for (Text path : {U"res://animations/hero.png", U"res://mods/hero.atlas.import", U"res://cards/atlas.tres",
                      U"res://mods/hero.spskel", U"user://hero.spatlas", U"res://notspatlas"}) {
        assert(!enabled(path));
    }

    using Scope = Load<Text>;
    int task, other;
    {
        Scope outer(&task, 2, U"base.pck");
        assert(Scope::caller(&task, 2) == &outer);
        assert(!Scope::caller(&task, 3)); // An unrelated nested format loader.
        assert(!Scope::caller(&other, 2)); // Another task while waiting on a worker.
        std::thread worker([&] { assert(!Scope::caller(&task, 2)); });
        worker.join();
        {
            Scope inner(&other, 4, U"a.pck");
            assert(Scope::caller(&other, 4) == &inner);
            assert(!Scope::caller(&task, 2));
        }
        assert(Scope::caller(&task, 2) == &outer);
    }
    assert(!Scope::caller(&task, 2));
}

static void test_pages() {
    constexpr Text source = U"res://星盘/Workshop 42/hero.atlas";
    constexpr Text data = U"\r\nversion: 4.2\r\nmain.png\r\nsize: 1667,1091\r\nfilter: Linear,Linear\r\n"
                          U"region.png\r\nbounds:2,3,4,5\r\n \r\nsub/副页 2.webp\r\nsize:1024,1024\r\npma: true\r\n"
                          U"region\nbounds:0,0,48,64\n\nfade_MASK.png\nsize:2048,2048\n\nlast.png\npma:false";
    assert(classify(source, data, U"res://星盘/Workshop 42/main.png") == Page::Straight);
    assert(classify(source, data, U"res://星盘/Workshop 42/sub/副页 2.webp") == Page::Premultiplied);
    assert(classify(source, data, U"res://星盘/Workshop 42/last.png") == Page::Straight);
    for (Text path : {U"res://星盘/Workshop 42/n_main.png", U"res://星盘/Workshop 42/s_main.png",
                      U"res://星盘/Workshop 42/custom_bump_main.png", U"res://星盘/Workshop 42/region.png",
                      U"res://星盘/Workshop 42/fade_MASK.png", U"res://星盘/Workshop 42/unrelated.png",
                      U"res://星盘/Workshop 42/../main.png", U"res://other/main.png"}) {
        assert(classify(source, data, path) == Page::Excluded);
    }
    assert(classify(source, {}, U"res://星盘/Workshop 42/main.png") == Page::Excluded);
    assert(classify(U"res://animations/enemy.atlas", U"enemy2.png\nsize:2048,1024", U"res://animations/enemy2.png") == Page::Straight);
    assert(same_pack(Page::Straight, U"base.pck", U"base.pck") == Page::Straight);
    assert(same_pack(Page::Premultiplied, U"a.pck", U"a.pck") == Page::Premultiplied);
    assert(same_pack(Page::Straight, U"base.pck", U"a.pck") == Page::Excluded);
    assert(same_pack(Page::Straight, U"a.pck", U"b.pck") == Page::Excluded);
    assert(same_pack(Page::Straight, {}, {}) == Page::Excluded);
}

static void test_sizes() {
    for (Page page : {Page::Unrelated, Page::Excluded}) {
        assert(!target(page, 2048, 2048, false).width);
    }
    assert(!target(Page::Straight, 511, 512, false).width);
    assert(!target(Page::Straight, 4096, 96, true).width);
    Size medium = target(Page::Straight, 769, 513, false);
    assert(medium.width == 576 && medium.height == 384);
    Size large = target(Page::Premultiplied, 2020, 1298, false);
    assert(large.width == 1010 && large.height == 649);
    Size odd = target(Page::Straight, 1667, 1091, false);
    assert(odd.width == 834 && odd.height == 546);
    Size mip = target(Page::Straight, 1667, 1091, true);
    assert(mip.width == 833 && mip.height == 545);
}

using Pixel = std::array<uint8_t, 4>;

static Pixel half(std::array<uint8_t, 16> src, bool pma = false) {
    Pixel out;
    resize<4>(src.data(), 2, 2, out.data(), {1, 1}, pma);
    return out;
}

static void test_edges() {
    // Straight-alpha coverage must ignore invisible green; PMA red is already scaled.
    assert((half({240,20,80,255, 0,255,0,0, 0,255,0,0, 0,255,0,0}) == Pixel{240,20,80,64}));
    assert((half({240,20,80,255, 0,0,0,0, 0,0,0,0, 0,0,0,0}, true) == Pixel{60,5,20,64}));
    assert((half({255,0,0,64, 0,0,255,192, 255,0,0,64, 0,0,255,192}) == Pixel{64,0,191,128}));
    assert((half({9,120,30,0, 9,120,30,0, 9,120,30,0, 9,120,30,0}) == Pixel{9,120,30,0}));
    assert((half({255,255,255,255, 255,255,255,255, 255,255,255,254, 255,255,255,255}) == Pixel{255,255,255,255}));

    // Two regions with a two-pixel transparent gutter. No red in blue, or vice versa.
    uint8_t sheet[8 * 2 * 4] = {};
    for (int i = 0; i < 16; ++i) {
        int x = i % 8;
        sheet[4 * i + (x < 3 ? 0 : 2)] = 255;
        sheet[4 * i + 3] = (x == 3 || x == 4) ? 0 : 255;
    }
    std::array<uint8_t, 16> reduced;
    resize<4>(sheet, 8, 2, reduced.data(), {4, 1}, false);
    assert((reduced == std::array<uint8_t, 16>{255,0,0,255, 255,0,0,128, 0,0,255,128, 0,0,255,255}));

    // The last source row and column must contribute even for an odd page.
    uint8_t odd[5 * 3 * 4] = {};
    odd[4 * 14 + 1] = odd[4 * 14 + 3] = 255;
    uint8_t dst[3 * 2 * 4];
    resize<4>(odd, 5, 3, dst, {3, 2}, false);
    assert(dst[21] == 255 && dst[23] == 128);

    // Center-aligned 75% RGB, including the fractional weights at both ends.
    uint8_t rgb[4 * 4 * 3];
    for (int i = 0; i < 16; ++i) {
        rgb[3 * i] = (i % 4) * 60;
        rgb[3 * i + 1] = (i / 4) * 60;
        rgb[3 * i + 2] = 31;
    }
    uint8_t smaller[3 * 3 * 3];
    resize<3>(rgb, 4, 4, smaller, {3, 3}, false);
    for (int i = 0; i < 9; ++i) {
        assert(smaller[3 * i] == 10 + (i % 3) * 80);
        assert(smaller[3 * i + 1] == 10 + (i / 3) * 80);
        assert(smaller[3 * i + 2] == 31);
    }
}

int main() {
    test_scope();
    test_pages();
    test_sizes();
    test_edges();
}
