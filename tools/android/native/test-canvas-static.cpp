// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. Exercise the Android upload
// helper with real GLES stores, including its no-map and two-range paths.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_canvas_static.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <memory>

namespace {
constexpr uint32_t capacity = 2048;
struct Rect {
    float world[6] = {1,0,0,1,0,0};
    float texel[2] = {0.5f,1};
    float tint[4] = {1,1,1,1};
    float margins[4] = {};
    float dst[4] = {-1,-1,1,2};
    float uv[4] = {0,0,0.5f,1};
    float pad[2] = {};
    uint32_t flags = 0, uniforms = 0, lights[4] = {};
};
static_assert(sizeof(Rect) == 128);
using Pixel = std::array<uint8_t,4>;
constexpr Pixel red{255,0,0,255}, green{0,255,0,255}, blue{0,0,255,255}, empty{};

GLuint shader(GLenum type, const char *code) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &code, nullptr);
    glCompileShader(id);
    GLint compiled;
    glGetShaderiv(id, GL_COMPILE_STATUS, &compiled);
    assert(compiled);
    return id;
}

Pixel pixel(int x) {
    Pixel p;
    glReadPixels(x, 4, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, p.data());
    return p;
}

void exercise() {
    GLuint program = glCreateProgram();
    GLuint vs = shader(GL_VERTEX_SHADER, R"(#version 300 es
        layout(location=8) in vec4 basis;
        layout(location=9) in vec4 origin_texel;
        layout(location=10) in vec4 tint;
        layout(location=12) in vec4 dst;
        layout(location=13) in vec4 src;
        out vec2 uv;
        out vec4 color;
        void main() {
            vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
            vec2 xy = mat2(basis.xy, basis.zw) * (dst.xy + corner * dst.zw);
            gl_Position = vec4(xy + origin_texel.xy, 0., 1.);
            uv = src.xy + corner * src.zw;
            color = tint;
        }
    )");
    GLuint fs = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
        precision highp float;
        uniform sampler2D page;
        in vec2 uv;
        in vec4 color;
        out vec4 result;
        void main() { result = texture(page, uv) * color; }
    )");
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    GLint linked;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    assert(linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    glUseProgram(program);
    glViewport(0, 0, 32, 8);
    GLuint pages[2];
    glGenTextures(2, pages);
    const Pixel texels[][2] = {{red,green}, {blue,red}};
    for (unsigned i = 0; i < 2; ++i) {
        glBindTexture(GL_TEXTURE_2D, pages[i]);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 2, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, texels[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    }
    GLuint vao, buffers[6];
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glGenBuffers(6, buffers);
    auto replace = [] { glBufferData(GL_ARRAY_BUFFER, capacity * sizeof(Rect), nullptr, GL_STREAM_DRAW); };
    for (GLuint buffer : buffers) {
        glBindBuffer(GL_ARRAY_BUFFER, buffer);
        replace();
    }
    auto cache = std::make_unique<Sts2CanvasInstanceCache>();
    const auto &stats = cache->stats;
    auto send = [&](unsigned slot, uint32_t first, const Rect *data, uint32_t count, bool orphan = false) {
        glBindBuffer(GL_ARRAY_BUFFER, buffers[slot]);
        if (orphan) replace();
        uint64_t before = stats.writes;
        cache->upload(buffers[slot], orphan, first, count, data);
        return stats.writes - before;
    };
    auto draw = [&](uint32_t start, uint32_t count, unsigned page) {
        glBindTexture(GL_TEXTURE_2D, pages[page]);
        for (GLuint a : {8u,9u,10u,12u,13u}) {
            uintptr_t offset = start * sizeof(Rect) + (a - 8) * 16;
            glVertexAttribPointer(a, 4, GL_FLOAT, GL_FALSE, sizeof(Rect), reinterpret_cast<void *>(offset));
            glEnableVertexAttribArray(a);
            glVertexAttribDivisor(a, 1);
        }
        glClear(GL_COLOR_BUFFER_BIT);
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count);
    };

    // Rotating slots must each be populated once. An equal-size texture swap
    // still goes through the live texture binding, even on an exact VBO hit.
    Rect left, moving;
    for (unsigned i = 0; i < 3; ++i) assert(send(i, 0, &left, 1) == 1);
    for (unsigned i = 0; i < 3; ++i) assert(send(i, 0, &left, 1) == 0);
    assert(stats.hits == 3 && stats.saved_bytes == 3 * sizeof(Rect));
    draw(0, 1, 0);
    assert(pixel(8) == red && pixel(24) == empty);
    assert(send(0, 0, &left, 1) == 0);
    draw(0, 1, 1);
    assert(pixel(8) == blue);
    moving.world[4] = 1;
    assert(send(0, 0, &moving, 1) == 1);
    draw(0, 1, 0);
    assert(pixel(8) == empty && pixel(24) == red);
    moving.tint[0] = 0.5f;
    assert(send(0, 0, &moving, 1) == 1);
    draw(0, 1, 0);
    auto faded = pixel(24);
    assert((faded[0] == 127 || faded[0] == 128) && faded[1] == 0 && faded[3] == 255);
    moving.uv[0] = 0.5f;
    assert(send(0, 0, &moving, 1) == 1);
    assert(send(0, 1, &left, 1) == 1);
    draw(0, 2, 0);
    assert(pixel(8) == red && pixel(24) == green);
    assert(send(0, 1, &left, 1) == 0);
    draw(1, 1, 0);
    assert(pixel(8) == red && pixel(24) == empty);

    // Replaying a glyph run must keep the draw order, but not the binding.
    auto &replay = cache->replay;
    Sts2CanvasReplay::Key key{};
    uint64_t ticket = 0;
    Rect list[] = {left, moving, left}, decoded[3];
    replay.remember(ticket, key, list, 3);
    assert(replay.restore(ticket, key, decoded, 3) == 0); // A full page must roll over normally.
    assert(replay.restore(ticket, key, decoded, 4) == 3);
    assert(!std::memcmp(decoded, list, sizeof(list)));
    send(0, 0, decoded, 3);
    draw(0, 3, 0);
    assert(pixel(8) == red && pixel(24) == green);
    draw(0, 1, 1);
    assert(pixel(8) == blue);
    auto changed = key;
    changed.world_and_texel[4] = 10;
    assert(replay.restore(ticket, changed, decoded, 4) == 0);
    changed = key;
    changed.modulate[3] = 0.5f;
    assert(replay.restore(ticket, changed, decoded, 4) == 0);
    changed = key;
    changed.world_and_texel[6] = 0.25f;
    assert(replay.restore(ticket, changed, decoded, 4) == 0);
    assert(replay.restore(0, key, decoded, 4) == 0);
    uint64_t other = 0;
    for (unsigned i = 0; i < 350; ++i) replay.remember(other, key, list, 3);
    assert(replay.restore(ticket, key, decoded, 4) == 0);
    assert(replay.restore(other, key, decoded, 4) == 3);

    // The next pass appends CPU row zero at GPU row one and fills the store.
    std::array<Rect, capacity> rows;
    rows.back() = moving;
    for (uint32_t i = 0; i < capacity; ++i) rows[i].lights[3] = i;
    auto verify = [&] {
        const void *data = glMapBufferRange(GL_ARRAY_BUFFER, 0, sizeof(rows), GL_MAP_READ_BIT);
        assert(data && std::memcmp(data, rows.data(), sizeof(rows)) == 0);
        assert(glUnmapBuffer(GL_ARRAY_BUFFER));
    };
    assert(send(0, 0, rows.data(), 1, true) == 1);
    assert(send(0, 1, rows.data() + 1, capacity - 1) == 1);
    assert(send(0, 1, rows.data() + 1, capacity - 1) == 0);
    assert(send(0, 0, rows.data(), capacity) == 0);
    verify();
    uint64_t saved = stats.saved_bytes;
    rows[9].texel[1] = 0.25f;
    rows.back().lights[3] ^= 0x80000000u;
    assert(send(0, 1, rows.data() + 1, capacity - 1) == 2);
    assert(stats.saved_bytes - saved == (capacity - 3) * sizeof(Rect));
    verify();
    saved = stats.saved_bytes;
    rows[511].world[5] = 0.001f;
    assert(send(0, 0, rows.data(), capacity) == 1);
    assert(stats.saved_bytes - saved == (capacity - 1) * sizeof(Rect));
    verify();
    for (uint32_t i = 1; i < capacity; i += 3) rows[i].uniforms = i;
    assert(send(0, 0, rows.data(), capacity) == 1);
    verify();

    // A rollover uses a different VBO, not the preceding buffer's valid rows.
    for (unsigned i = 1; i < 3; ++i) {
        assert(send(i, 0, rows.data(), capacity) == 1);
        verify();
    }
    for (unsigned i = 0; i < 3; ++i) assert(send(i, 0, rows.data(), capacity) == 0);
    draw(capacity - 1, 1, 0);
    GLsync fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    // Orphan immediately after a queued draw, then rewrite a tiny prefix.
    // No block of the old store may survive; other buffers must still hit.
    assert(send(2, 0, rows.data(), 1, true) == 1);
    assert(send(2, 2, rows.data() + 2, 1) == 1);
    assert(send(2, 1, rows.data() + 1, 1) == 1);
    assert(send(2, 0, rows.data(), 3) == 0);
    assert(send(2, 3, rows.data() + 3, capacity - 4) == 1);
    assert(send(2, capacity - 1, &left, 1) == 1);
    assert(pixel(24) == green);
    glDeleteSync(fence);
    draw(capacity - 1, 1, 0);
    assert(pixel(8) == red && pixel(24) == empty);
    assert(send(1, 0, rows.data(), capacity) == 0);
    verify();

    // Exceed the entire cache budget. A replacement carrying identical bytes
    // under a different GL name must not turn the first slot into a false hit.
    for (unsigned i = 0; i < 6; ++i) {
        rows[0].flags = 100 + i;
        assert(send(i, 0, rows.data(), capacity) != 0);
    }
    assert(send(0, 0, rows.data(), capacity) != 0);
    verify();
    assert(send(0, 0, rows.data(), capacity) == 0);
    assert(glGetError() == GL_NO_ERROR);
    std::printf("PASS: canvas GLES runs=%llu hits=%llu partial=%llu writes=%llu saved_bytes=%llu/%llu\n",
        (unsigned long long)stats.runs, (unsigned long long)stats.hits, (unsigned long long)stats.partial,
        (unsigned long long)stats.writes, (unsigned long long)stats.saved_bytes, (unsigned long long)stats.requested_bytes);
    glDeleteVertexArrays(1, &vao);
    glDeleteBuffers(6, buffers);
    glDeleteTextures(2, pages);
    glDeleteProgram(program);
}
} // namespace

int main() {
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint pbuffer[] = {EGL_WIDTH,32,EGL_HEIGHT,8,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pbuffer);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    exercise();
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
}
