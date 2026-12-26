// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. Optional argv[1]: unpacked
// v0.115.0 project root. Link EGL, GLESv2 and libpng.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <png.h>
#include "sts2_spine_atlas.h"
#include "sts2_spine_contour.h"
#include "sts2_spine_stream.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <string>

namespace {
using Sts2Spine::Contour;
using Sts2Spine::Stream;
using Point = Contour::Point;
using Vertex = Contour::Attribute;
using Quad = std::array<Vertex, 4>;
using Pose = std::array<Point, 4>;
using Pixels = std::vector<uint8_t>;
constexpr Pose pose = {{{20, 12}, {108, 24}, {116, 112}, {28, 100}}};
constexpr uint16_t indices[] = {0, 1, 2, 2, 3, 0};
const uint8_t *bytes(const void *data) { return static_cast<const uint8_t *>(data); }

Quad region(float l, float t, float r, float b, int rotation = 0, bool mirror = false) {
    Quad q = {{{0xffc0ffff, {l,t}}, {0xffc0ffff, {r,t}}, {0xffc0ffff, {r,b}}, {0xffc0ffff, {l,b}}}};
    std::rotate(q.begin(), q.begin() + rotation, q.end());
    if (mirror) std::swap(q[1], q[3]);
    return q;
}

bool append(Stream &stream, const Pose &p, const Quad &q, Contour *bounds) {
    if (bounds && bounds->append(stream, bytes(p.data()), bytes(q.data()), bytes(indices))) return true;
    assert(stream.append(bytes(p.data()), bytes(q.data()), 4, bytes(indices), 6));
    return false;
}

GLuint shader(GLenum type, const char *code) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &code, nullptr);
    glCompileShader(id);
    GLint ok;
    glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    assert(ok);
    return id;
}

Pixels draw(Stream &stream) {
    stream.upload([] {});
    glBindVertexArray(stream.array);
    glClear(GL_COLOR_BUFFER_BIT);
    stream.draw(0, stream.index_count);
    glBindVertexArray(0);
    Pixels pixels(128*128*4);
    glReadPixels(0, 0, 128, 128, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    assert(glGetError() == GL_NO_ERROR);
    return pixels;
}

void compare(const Pixels &original, const Pixels &trimmed) {
    int visible = 0;
    for (size_t i = 0; i < original.size(); ++i) {
        if (std::abs(int(original[i]) - trimmed[i]) > 2) {
            fprintf(stderr, "Mismatch at %zu,%zu channel %zu: %u vs %u\n", i/4%128, i/512, i%4, original[i], trimmed[i]);
            std::abort();
        }
        visible += i % 4 == 3 && original[i] > 64;
    }
    assert(visible > 0);
}

float area(const Stream &stream) {
    Point xy[8];
    assert(stream.vertex_count <= 8);
    memcpy(xy, stream.vertices, stream.vertex_count * sizeof(Point));
    float sum = 0;
    for (unsigned i = 0; i < stream.index_count; i += 3) {
        Point a = xy[stream.indices[i]], b = xy[stream.indices[i+1]], c = xy[stream.indices[i+2]];
        float det = (b.x-a.x)*(c.y-a.y) - (c.x-a.x)*(b.y-a.y);
        assert(det > 0);
        sum += det;
    }
    return sum / 2;
}

void atlas(const std::string &root) {
    const std::string base = root + "/animations/characters/ironclad/ironclad";
    png_image image{};
    image.version = PNG_IMAGE_VERSION;
    assert(png_image_begin_read_from_file(&image, (base + ".png").c_str()));
    image.format = PNG_FORMAT_RGBA;
    Pixels source(PNG_IMAGE_SIZE(image));
    assert(png_image_finish_read(&image, nullptr, source.data(), 0, nullptr));
    const int width = image.width, height = image.height;
    png_image_free(&image);
    using namespace Sts2SpineAtlas;
    Size size = target(Page::Straight, width, height, false);
    assert(size.width && size.width < width);
    Pixels reduced(size.width * size.height * 4);
    resize<4>(source.data(), width, height, reduced.data(), size, false);
    auto bounds = Contour::measure(reduced.data(), reduced.size(), size.width, size.height, 1);
    assert(bounds);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, size.width, size.height, 0, GL_RGBA, GL_UNSIGNED_BYTE, reduced.data());
    Stream stream;
    std::ifstream file(base + ".atlas");
    int hits = 0, rotated = 0;
    float saved = 0;
    for (std::string line; std::getline(file, line);) {
        int x, y, w, h;
        if (sscanf(line.c_str(), "bounds:%d,%d,%d,%d", &x, &y, &w, &h) != 4) continue;
        bool turn = false;
        while (file.peek() == 'o' || file.peek() == 'r') {
            const auto pos = file.tellg();
            std::getline(file, line);
            if (line.find("rotate:90") == 0) { turn = true; std::swap(w,h); break; }
            if (line.find("offsets:") != 0) { file.seekg(pos); break; }
        }
        const Quad q = region(float(x)/width, float(y)/height, float(x+w)/width, float(y+h)/height, turn);
        stream.reset();
        if (!append(stream, pose, q, bounds.get())) continue;
        const float cropped = area(stream);
        const auto cut = draw(stream);
        stream.reset();
        append(stream, pose, q, nullptr);
        compare(draw(stream), cut);
        saved += 1 - cropped / area(stream);
        rotated += turn;
        ++hits;
    }
    assert(hits > 0 && rotated > 0 && saved > 0.1f * hits);
    printf("Reduced atlas: %d contoured regions (%d rotated), mean area saved %.1f%%\n", hits, rotated, 100*saved/hits);
}

void exercise() {
    // Left slot has four clear corners. Its right neighbour is a full cell,
    // with opaque bleed inside the bilinear footprint of the slot boundary.
    Pixels page(256 * 128 * 4, 255);
    for (int y = 0; y < 128; ++y) {
        for (int x = 0; x < 256; ++x) {
            auto *rgba = page.data() + 4*(256*y+x);
            rgba[0] = x;
            rgba[1] = y;
            if (x < 128 && std::abs(x-64)+std::abs(y-64) > 61) rgba[3] = 0;
        }
    }
    auto bounds = Contour::measure(page.data(), page.size(), 256, 128, 1);
    assert(bounds && !Contour::measure(page.data(), page.size()-1, 256, 128, 1));
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 256, 128, 0, GL_RGBA, GL_UNSIGNED_BYTE, page.data());
    const Quad a = region(0, 0, 0.5f, 1), b = region(0.5f, 0, 1, 1);
    Stream stream;
    append(stream, pose, a, nullptr);
    const float full = area(stream);
    stream.reset();
    assert(append(stream, pose, a, bounds.get()));
    assert(area(stream) < full * 0.84f && stream.index_count > 6);
    for (int step = 0; step < 8; ++step) {
        Quad q = region(0, 0, 0.5f, 1, step % 4, step >= 4);
        for (auto &v : q) v.color -= (step * 12u) << 24;
        Pose moved = pose;
        for (auto &p : moved) p.x += step;
        auto submit = [&](Contour *c) {
            stream.reset();
            assert(!append(stream, pose, b, c));
            assert(append(stream, moved, q, c) == bool(c));
            assert(append(stream, pose, a, c) == bool(c));
            return draw(stream);
        };
        auto reference = submit(nullptr);
        compare(reference, submit(bounds.get()));
        const auto rebased = stream.rebased_indices;
        const auto hits = stream.attribute_cache.hits;
        compare(reference, submit(bounds.get()));
        assert(stream.rebased_indices == rebased && stream.attribute_cache.hits == hits + 1);
    }
    stream.reset();
    Pose warped = pose;
    warped[2].x -= 3;
    assert(!append(stream, warped, a, bounds.get()));
    Quad bad = a;
    bad[1].uv.y = 0.1f;
    assert(!append(stream, pose, bad, bounds.get()));
    bad = a;
    bad[2].color = 0;
    assert(!append(stream, pose, bad, bounds.get()));
    constexpr uint16_t alternate[] = {0,1,3,1,2,3};
    assert(!bounds->append(stream, bytes(pose.data()), bytes(a.data()), bytes(alternate)));
    for (bool vertices : {true, false}) {
        stream.reset();
        stream.vertex_count = vertices ? Stream::MAX_VERTICES - 4 : 0;
        stream.index_count = vertices ? 0 : Stream::MAX_INDICES - 6;
        assert(!append(stream, pose, a, bounds.get()));
        assert(stream.vertex_count == (vertices ? Stream::MAX_VERTICES : 4));
        assert(stream.index_count == (vertices ? 6 : Stream::MAX_INDICES));
    }
    for (int side : {4,8}) {
        const int n = 128 / side;
        Pixels blocks(16*n*n, 255);
        for (int i = 0; i < n*n; ++i) {
            auto *block = blocks.data() + i*16;
            block[0] = 0xfc;
            block[1] = 0xfd;
            if (std::abs(i%n-n/2) + std::abs(i/n-n/2) > n/3) block[14] = block[15] = 0;
        }
        blocks[1] = 0xff; // Non-LDR encoding even though alpha bytes are zero.
        blocks[16*(n-1)+14] = 1;
        auto compressed = Contour::measure(blocks.data(), blocks.size(), 128, 128, side);
        stream.reset();
        assert(compressed && append(stream, pose, region(0,0,1,1), compressed.get()));
        assert((compressed->rows[0] & 1) && (compressed->rows[0] & (uint64_t(1) << (n-1))));
    }
}
} // namespace

int main(int argc, char **argv) {
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint pbuffer[] = {EGL_WIDTH,128,EGL_HEIGHT,128,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pbuffer);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    GLuint program = glCreateProgram();
    auto vs = shader(GL_VERTEX_SHADER, R"(#version 300 es
        layout(location=0) in vec2 xy;
        layout(location=3) in vec4 tint;
        layout(location=4) in vec2 uv;
        out vec4 rgba;
        out vec2 coords;
        void main() { gl_Position=vec4(xy/64.-1., 0., 1.); rgba=tint; coords=uv; }
    )");
    auto fs = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
        precision highp float;
        in vec4 rgba;
        in vec2 coords;
        uniform sampler2D page;
        out vec4 pixel;
        void main() { pixel=rgba*texture(page, coords); }
    )");
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    glUseProgram(program);
    glViewport(0, 0, 128, 128);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    GLuint page;
    glGenTextures(1, &page);
    glBindTexture(GL_TEXTURE_2D, page);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    exercise();
    if (argc > 1) atlas(argv[1]);
    // A room with many atlases must still be drawable if no new mask fits.
    Pixels solid(2048*2048*4, 255);
    auto load = [&] { return Contour::measure(solid.data(), solid.size(), 2048, 2048, 1); };
    std::vector<std::shared_ptr<Contour>> pages;
    for (int i = 0; i < 16; ++i) {
        auto next = load();
        if (!next) break;
        pages.push_back(std::move(next));
    }
    assert(!pages.empty() && !load());
    auto alias = pages.back();
    pages.pop_back();
    assert(!load());
    alias.reset();
    assert(load());
    pages.clear();
    assert(!Contour::live_bytes);
    glDeleteTextures(1, &page);
    glDeleteShader(vs);
    glDeleteShader(fs);
    glDeleteProgram(program);
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    puts("PASS: Spine contour GLES: pixels, bleed, rotation, mirrors, tint, poses, cache, capacity and ASTC.");
}
