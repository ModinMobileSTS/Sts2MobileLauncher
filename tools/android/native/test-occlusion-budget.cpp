// c++ -std=c++17 -O2 -I"$G/drivers/gles3/storage" -I"$G/platform/android" test-occlusion-budget.cpp && ./a.out
#include "sts2_opaque_tiles.h"
#include "sts2_direct_window.h"
#include <cassert>
#include <cstdio>

namespace {
using namespace Sts2Opaque;
constexpr int W = 1536, H = 1152;
constexpr View view = { W, H, 1, 1, 0, 0, true };
constexpr Tiles solid = { { { 0, 0, GRID, GRID } }, 1 };
constexpr Tiles transparent = {};
struct Quad {
    float world[6] = { 1, 0, 0, 1, 0, 0 };
    float modulation[4] = { 1, 1, 1, 1 };
    float msdf[4] = {};
    float dst_rect[4] = { 0, 0, W, H };
    float src_rect[4] = { 0, 0, 1, 1 };
};

Quad box(int x, int y, int w, int h) {
    Quad q;
    q.dst_rect[0] = x;
    q.dst_rect[1] = y;
    q.dst_rect[2] = w;
    q.dst_rect[3] = h;
    return q;
}

bool cropped(Quad front, Quad back = {}, View v = view, const Tiles *victim = &transparent) {
    Sweep s;
    s.record(1, v, &front, 1, &solid, 1024, 1024);
    s.record(0, v, &back, 1, victim, 1024, 1024);
    return s.take(0) != nullptr;
}

void thresholds() {
    // Four segments cost 294912 pixels. Equality does not pay for the split.
    for (int w : {575, 576, 577}) {
        assert(cropped(box(100, 100, w, 512)) == (w > 576));
    }
    // The same area can pay for an edge crop but not four interior draws.
    assert(cropped(box(0, 0, 128, H)));
    assert(!cropped(box(64, 64, 256, 576)));
    // Two segments: the top and bottom boundary pixels of the victim are
    // uncertain. A raw 128 * 1026 exceeds 131072, but 128 * 1024 does not.
    assert(!cropped(box(64, 0, 128, H), box(0, 0, W, 1026)));
    assert(cropped(box(64, 0, 129, H), box(0, 0, W, 1026)));
    assert(!cropped(box(0, 128, 416, 512))); // three segments, 212992 before inset
    assert(cropped(box(0, 128, 418, 512)));

    // A cheaper, smaller edge cut must beat the larger four-way split.
    Sweep s;
    Quad edge = box(0, 0, 160, H), center = box(400, 200, 600, 512), back;
    s.record(2, view, &center, 1, &solid, 1024, 1024);
    s.record(1, view, &edge, 1, &solid, 1024, 1024);
    s.record(0, view, &back, 1, &transparent, 1024, 1024);
    const auto *cut = s.take(0);
    assert(cut && cut->hole.l == 0 && cut->hole.r == 160);
}

void fallback() {
    Quad front = box(100, 100, 256, 256), back;
    View legacy = view;
    legacy.budget_splits = false;
    assert(cropped(front, back, legacy));
    assert(cropped(front, back, view, nullptr)); // mip/minify: previous victim path
    assert(!cropped(front));
    assert(!cropped(box(0, 0, 100, 100)));
    assert(!cropped(Quad{}, box(0, 0, 64, 64)));
    front = Quad{};
    front.world[1] = .001f;
    assert(!cropped(front));
    assert(!cropped(Quad{}, front));
    front = Quad{};
    front.modulation[3] = .999f;
    assert(!cropped(front));
    Sweep s;
    front = Quad{};
    s.record(3, view, &front, 1, &solid, 1024, 1024);
    s.barrier(); // clip, material or screen reader
    s.record(2, view, &back, 1, &transparent, 1024, 1024);
    assert(!s.take(2));
    s.record(1, view, &front, 1, &solid, 1024, 1024);
    s.record(0, view, &back, 1, &transparent, 1024, 1024);
    const auto *cut = s.take(0);
    assert(cut && cut->hidden() && !s.take(0));
    cut->draw([](int, int, int, int) { assert(false); });

    // Large bounding box, little actual work covered in sparse bands.
    Quad bands[2];
    bands[0].msdf[2] = bands[1].msdf[2] = 1;
    bands[0].msdf[3] = .25f;
    bands[1].msdf[1] = .75f;
    bands[1].msdf[3] = 1;
    front = box(256, 200, 1024, 752);
    Sweep sparse;
    sparse.record(1, view, &front, 1, &solid, 1024, 1024);
    sparse.record(0, view, bands, 2, &transparent, 1024, 1024);
    assert(!sparse.take(0));
}

void flipped_window() {
    constexpr Tiles half = { { { 0, 0, GRID, GRID / 2 } }, 1 };
    for (int flip : {1, -1}) {
        Quad front = box(100, 50, 1024, 1024), back;
        front.src_rect[3] = flip;
        Sweep s;
        s.record(1, view, &front, 1, &half, 1024, 1024);
        s.record(0, view, &back, 1, &transparent, 1024, 1024);
        const auto *cut = s.take(0);
        assert(cut && !cut->hidden());
        for (int height : {0, H}) {
            // Compare each emitted scissor to the expected visible region in
            // framebuffer coordinates, not just total area (wrong Y has equal area).
            const int bottom = flip > 0 ? 50 : 564;
            const int y0 = height ? H - bottom - 510 : bottom;
            const Box hole = { 100, y0, 1124, y0 + 510 };
            Box pieces[4];
            int n = 0, pixels = 0;
            cut->draw([&](int x, int y, int w, int h) {
                y = Sts2DirectWindow::scissor_y(height, y, h);
                const Box b = { x, y, x + w, y + h };
                assert(n < 4 && w > 0 && h > 0 && x >= 0 && y >= 0 && b.r <= W && b.t <= H);
                assert(!b.intersect(hole).area());
                for (int i = 0; i < n; ++i) assert(!b.intersect(pieces[i]).area());
                pieces[n++] = b;
                pixels += b.area();
            });
            assert(n == 4 && pixels == W * H - hole.area());
        }
    }
}
} // namespace

int main() {
    thresholds();
    fallback();
    flipped_window();
    puts("PASS: opaque split budgets, sparse savings, barriers, UV flips and window scissors.");
}
