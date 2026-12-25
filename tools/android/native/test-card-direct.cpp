// Run with EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. The reference
// path draws into a transparent backbuffer and unpremultiplies it, as in GLES3.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_card_direct.h"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>

namespace {
namespace Card = Sts2CardDirect;
constexpr int size = 64;
constexpr uint64_t portrait = 41, ancient = 42;
using Color = std::array<float, 4>;
constexpr Color white{1, 1, 1, 1}, fade{1, 1, 1, 0.65f}, tint{0.3f, 0.8f, 1, 1};
using Pixels = std::array<unsigned char, size * size * 4>;

GLuint shader(GLenum type, int count, const char **source) {
    GLuint stage = glCreateShader(type);
    glShaderSource(stage, count, source, nullptr);
    glCompileShader(stage);
    GLint compiled;
    glGetShaderiv(stage, GL_COMPILE_STATUS, &compiled);
    if (!compiled) {
        char log[2048];
        glGetShaderInfoLog(stage, sizeof(log), nullptr, log);
        std::fprintf(stderr, "%s\n", log);
    }
    assert(compiled);
    return stage;
}

GLuint program() {
    const char *vertex = R"(#version 300 es
void main() {
    gl_Position = vec4(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0, 0.0, 1.0);
})";
    const char *pixel[] = {R"(#version 300 es
precision highp float;
uniform highp sampler2D image;
uniform int mode, row;
uniform vec4 tint;
out vec4 result;
#define varying
vec4 COLOR;
)", Card::rgb10_fragment, R"(
void main() {
    ivec2 xy = ivec2(gl_FragCoord.xy);
    if (mode == 0) {
        result = tint;
        return;
    }
    if (mode <= 2) {
        // A 48-wide portrait region, with padding texels on both sides.
        COLOR = tint;
        vertex();
        COLOR *= texelFetch(image, ivec2(1 + (xy.x - 8) / 6, row), 0);
        if (mode == 2) { fragment(); }
        result = COLOR;
        return;
    }
    vec4 c = texelFetch(image, xy, 0);
    if (mode == 4 && xy.x < 24) { discard; }
    if (mode == 5) {
        c = 0.5 * (c + texelFetch(image, xy + ivec2(3, 0), 0));
    }
    if (c.a > 0.0001) { c.rgb /= c.a; }
    result = c * tint;
})"};
    GLuint vs = shader(GL_VERTEX_SHADER, 1, &vertex), fs = shader(GL_FRAGMENT_SHADER, 3, pixel);
    GLuint p = glCreateProgram();
    glAttachShader(p, vs);
    glAttachShader(p, fs);
    glLinkProgram(p);
    GLint linked;
    glGetProgramiv(p, GL_LINK_STATUS, &linked);
    assert(linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    return p;
}

GLuint texture(GLenum format, int width, int height) {
    GLuint name;
    glGenTextures(1, &name);
    glBindTexture(GL_TEXTURE_2D, name);
    glTexStorage2D(GL_TEXTURE_2D, 1, format, width, height);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    return name;
}

void exercise(GLuint p, GLuint atlas, bool rgb10) {
    GLuint buffers[2], colors[2];
    glGenFramebuffers(2, buffers);
    for (int i = 0; i != 2; ++i) {
        colors[i] = texture(rgb10 ? GL_RGB10_A2 : GL_RGBA8, size, size);
        glBindFramebuffer(GL_FRAMEBUFFER, buffers[i]);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colors[i], 0);
        assert(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    }
    const GLint mode = glGetUniformLocation(p, "mode"), row = glGetUniformLocation(p, "row");
    const GLint color = glGetUniformLocation(p, "tint");
    auto target = [&](int i) {
        glBindFramebuffer(GL_FRAMEBUFFER, buffers[i]);
        bool alpha = i == 1 || !rgb10;
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, alpha ? GL_ONE : GL_ZERO, alpha ? GL_ONE_MINUS_SRC_ALPHA : GL_ONE);
    };
    auto quad = [&](GLuint source, int pass, const Color &modulate, int x, int y, int w, int h) {
        glBindTexture(GL_TEXTURE_2D, source);
        glScissor(x, y, w, h);
        glUniform1i(mode, pass);
        glUniform4fv(color, 1, modulate.data());
        glDrawArrays(GL_TRIANGLES, 0, 3);
    };
    const Card::Layer plain{white.data(), white.data(), false, false, false};
    Card::Draw draw{portrait, portrait, 2, false, false, false, false, white.data(), white.data(), plain, plain};
    auto render = [&](bool direct, bool compensate = true) {
        target(0);
        glScissor(0, 0, size, size);
        glClearColor(0.2f, 0.35f, 0.7f, rgb10 ? 1.0f : 0.55f);
        glClear(GL_COLOR_BUFFER_BIT);
        if (draw.first) {
            if (!direct) {
                target(1);
                glClearColor(0, 0, 0, 0);
                glClear(GL_COLOR_BUFFER_BIT);
            }
            Color image, group;
            for (int i = 0; i < 4; ++i) {
                float inherited = draw.inherited_modulate[i] * draw.group.modulate[i];
                image[i] = inherited * draw.image.self_modulate[i] * draw.image.modulate[i] * draw.texture_modulate[i];
                group[i] = inherited * draw.group.self_modulate[i];
            }
            glUniform1i(row, draw.first == ancient);
            quad(atlas, direct && rgb10 && compensate ? 2 : 1, image, 8, 12, 48, 40);
            if (draw.other_visible || draw.extra_content) {
                quad(atlas, 0, {1, 0, 0, 0.65f}, 20, 14, 20, 20);
            }
            if (!direct) {
                target(0);
                int pass = draw.mask || draw.group.material ? 4 : (draw.mipmaps || draw.image.material ? 5 : 3);
                quad(colors[1], pass, group, 7, 11, 50, 42);
            }
        }
        // A sibling above the portrait must still cover it.
        quad(atlas, 0, {0, 1, 0, 1}, 18, 36, 30, 8);
        Pixels pixels;
        glReadPixels(0, 0, size, size, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        assert(glGetError() == GL_NO_ERROR);
        assert(pixels[(38 * size + 21) * 4 + 1] == 255);
        return pixels;
    };
    Sts2PowerSaving::textures.store(false, std::memory_order_relaxed);
    const auto ordinary = render(false);
    assert(ordinary[(18 * size + 8) * 4] > 210);
    if (rgb10) assert(ordinary != render(true, false)); // A naive bypass loses 2-bit alpha.
    auto compare = [&](bool expected, bool changed = false) {
        const bool direct = Card::enabled(white.data(), false) && draw.direct(rgb10);
        assert(direct == expected);
        const auto stock = render(false), actual = render(direct);
        if (changed) assert(stock != ordinary);
        for (size_t i = 0; i < stock.size(); ++i) {
            assert(std::abs(int(stock[i]) - int(actual[i])) <= (direct ? 1 : 0));
        }
    };
    compare(false);
    Sts2PowerSaving::enable_textures();
    assert(!Card::enabled(tint.data(), false) && !Card::enabled(white.data(), true));
    compare(true);
    draw.group.material = true; compare(false, true);
    draw.group.material = false; draw.image.material = true; compare(false, true);
    draw.image.material = false; draw.first = ancient; compare(false, true);
    draw.first = 0; compare(false, true);
    draw.first = portrait; compare(true);
    draw.other_visible = true; compare(false, true);
    draw.other_visible = false; draw.extra_content = true; compare(false, true);
    draw.extra_content = false; draw.mask = true; compare(false, true);
    draw.mask = false; draw.mipmaps = true; compare(false, true);
    draw.mipmaps = false; draw.inherited_modulate = fade.data(); compare(rgb10, true);
    constexpr Color shadow{0, 0, 0, .75f}, dim{.73f, .73f, .73f, 1}, boosted{1.25f, 1, 1, .5f};
    for (auto *inherited : {&shadow, &dim, &tint}) {
        draw.inherited_modulate = inherited->data();
        compare(rgb10, true);
    }
    draw.mask = true; compare(false, true);
    draw.mask = false; draw.inherited_modulate = boosted.data(); compare(false, true);
    draw.inherited_modulate = white.data(); draw.group.self_modulate = tint.data(); compare(false, true);
    draw.group = plain; draw.image.modulate = tint.data(); compare(false, true);
    draw.image = plain; draw.texture_modulate = fade.data(); compare(false, true);
    draw.texture_modulate = white.data(); draw.group.inherited = true; compare(false);
    draw.group = plain; draw.image.effects = true; compare(false);
    draw.image = plain; draw.portrait = 0; compare(false);
    draw.portrait = portrait; draw.children = 3; compare(false);
    draw.children = 1; compare(true);
    glDeleteFramebuffers(2, buffers);
    glDeleteTextures(2, colors);
}
} // namespace

int main() {
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint dimensions[] = {EGL_WIDTH, size, EGL_HEIGHT, size, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, dimensions);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    GLuint p = program();
    glUseProgram(p);
    glViewport(0, 0, size, size);
    glEnable(GL_BLEND);
    glEnable(GL_SCISSOR_TEST);
    glDisable(GL_DITHER);
    GLuint atlas = texture(GL_RGBA8, 10, 2);
    unsigned char data[2][10][4]{};
    const unsigned char alpha[] = {255, 0, 21, 64, 127, 128, 204, 230};
    for (int i = 0; i < 8; ++i) {
        data[0][i + 1][0] = 230; data[0][i + 1][1] = 73;
        data[0][i + 1][2] = 25; data[0][i + 1][3] = alpha[i];
        data[1][i + 1][2] = 255; data[1][i + 1][3] = 255;
    }
    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 10, 2, GL_RGBA, GL_UNSIGNED_BYTE, data);
    exercise(p, atlas, true);
    exercise(p, atlas, false);
    glDeleteTextures(1, &atlas);
    glDeleteProgram(p);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    std::puts("PASS: GLES card portrait group bypass, RGB10_A2 and RGBA8 pixels, material and visibility transitions.");
}
