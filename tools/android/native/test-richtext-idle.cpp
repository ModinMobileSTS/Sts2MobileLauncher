// c++ -std=c++17 -O2 -I<patched-godot>/scene/gui test-richtext-idle.cpp $(pkg-config --cflags --libs cairo)
#include "sts2_richtext_idle.h"
#include <cassert>
#include <cairo.h>
#include <cstdio>
#include <ctime>
#include <cstring>
#include <initializer_list>

using Label = Sts2RichTextIdle::Label;

// Compare actual text pixels on retained vs. continuously rebuilt CPU surfaces.
// Godot still owns shaping and draws in the game; no production glyph cache or
// approximation of its colors, transforms, outline or kerning is introduced.
struct Surface {
    cairo_surface_t *image = cairo_image_surface_create(CAIRO_FORMAT_ARGB32, 240, 90);
    cairo_t *canvas = cairo_create(image);
    int draws = 0;
    std::clock_t ticks = 0;

    ~Surface() {
        cairo_destroy(canvas);
        cairo_surface_destroy(image);
    }

    void draw(const char *text, int width, double fontSize, double red, int offset) {
        const auto start = std::clock();
        cairo_set_source_rgb(canvas, .1, .12, .15);
        cairo_paint(canvas);
        cairo_select_font_face(canvas, "sans", CAIRO_FONT_SLANT_NORMAL, CAIRO_FONT_WEIGHT_BOLD);
        cairo_set_font_size(canvas, fontSize);
        cairo_text_extents_t bounds;
        cairo_text_extents(canvas, text, &bounds);
        assert(bounds.width > 0);
        const double x = (width - bounds.width) / 2 - bounds.x_bearing;
        cairo_set_source_rgb(canvas, .02, .02, .02);
        cairo_move_to(canvas, x + 2, 52 + offset);
        cairo_show_text(canvas, text);
        cairo_set_source_rgb(canvas, red, .8, .1);
        cairo_move_to(canvas, x, 50 + offset);
        cairo_show_text(canvas, text);
        cairo_surface_flush(image);
        assert(cairo_status(canvas) == CAIRO_STATUS_SUCCESS);
        ticks += std::clock() - start;
        ++draws;
    }

    bool equals(const Surface &other) const {
        return !std::memcmp(cairo_image_surface_get_data(image), cairo_image_surface_get_data(other.image),
            cairo_image_surface_get_stride(image) * cairo_image_surface_get_height(image));
    }
};

static void invalidation() {
    Sts2RichTextColors colors;
    assert(colors.add(11, 2) && colors.add(12, 3));
    Sts2RichTextIdle clock;
    Surface stock, retained;
    int frame = 0, probes = 0;
    auto paint = [&](const char *text, int width, double fontSize, double red, bool dirty, bool timed, uint64_t script) {
        ++frame;
        const int offset = timed ? frame % 8 : 0;
        stock.draw(text, width, fontSize, red, offset);
        if (dirty || timed) assert(!stock.equals(retained));
        if (dirty || !clock.sleeping()) {
            retained.draw(text, width, fontSize, red, offset);
            clock.suspend(true, {}, [&]() -> uint16_t {
                ++probes;
                const auto outer = colors.match(11, 2), inner = colors.match(12, script);
                if (!outer || !inner) return 0;
                return outer | inner;
            });
        }
        assert(stock.equals(retained));
    };
    for (int i = 0; i < 120; ++i) paint("Deal 6 damage", 240, 18, .9, !i, false, 3);
    assert(retained.draws == 1 && probes == 1);
    std::printf("Cairo CPU 120 static frames: %d/%d redraws, %.3f/%.3f ms (retained/stock)\n",
        retained.draws, stock.draws, 1e3 * retained.ticks / CLOCKS_PER_SEC, 1e3 * stock.ticks / CLOCKS_PER_SEC);

    // Existing redraw requests must work even when no more clock ticks are sent.
    paint("Deal 6 damage", 218, 18, .9, true, false, 3);
    paint("Deal 6 damage", 218, 20, .9, true, false, 3);
    paint("Deal 6 damage", 218, 20, .3, true, false, 3);
    assert(probes == 1 && clock.invalidate() == 3);
    paint("Deal 9 damage", 218, 20, .3, true, false, 3);
    assert(clock.invalidate() == 3);
    paint("9 dégâts", 218, 20, .3, true, false, 3);
    assert(retained.draws == 6 && probes == 3);

    // Same effect object, different script; keep ticking even when nested in a
    // known static tag. A rejected stack is not re-walked on subsequent draws.
    assert(clock.invalidate() == 3);
    for (int i = 0; i < 30; ++i) paint("9 dégâts", 218, 20, .3, false, true, 42);
    assert(retained.draws == 36 && probes == 4 && !clock.sleeping());
    assert(!clock.invalidate());
    for (int i = 0; i < 10; ++i) paint("9 dégâts", 218, 20, .3, false, false, 3);
    assert(retained.draws == 37 && probes == 5 && clock.sleeping());
}

static void eligibility() {
    Sts2RichTextColors colors;
    assert(colors.add(10, 20));
    assert(!colors.match(99, 20) && !colors.match(10, 99));
    auto inspect = [&]() { return colors.match(10, 20); };
    Sts2RichTextIdle clock;
    assert(!clock.suspend(false, {}, inspect));
    assert(clock.suspend(true, {}, inspect));
    for (auto field : {&Label::threaded, &Label::scrolling, &Label::selectable, &Label::parent_material,
             &Label::material, &Label::draw_observer}) {
        Label label{};
        label.*field = true;
        assert(clock.invalidate() == 1);
        assert(!clock.suspend(true, label, inspect) && !clock.sleeping());
        clock.invalidate();
        assert(clock.suspend(true, {}, inspect));
    }
    // Appending a built-in animation or unknown item vetoes the whole parsed stack.
    assert(clock.invalidate() == 1);
    assert(!clock.suspend(true, {}, []() { return uint16_t(0); }));
    assert(!clock.sleeping());
}

int main() {
    eligibility();
    invalidation();
}
