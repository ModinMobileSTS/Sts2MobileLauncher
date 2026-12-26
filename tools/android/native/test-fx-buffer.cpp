// c++ -std=c++17 -I$GODOT -I$GODOT/drivers/gles3/storage test-fx-buffer.cpp -lEGL -lGLESv2 -lwebp
// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./a.out /path/to/SlayTheSpire2.pck
#include "platform/android/sts2_fx_policy.h"
#include "sts2_fx_buffer.h"
#include <EGL/egl.h>
#include <webp/decode.h>
#include <array>
#include <cassert>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {
using namespace Sts2Fx;
using Image = std::vector<uint8_t>;

template <typename T> T read(std::ifstream &in) {
    T value;
    assert(in.read(reinterpret_cast<char *>(&value), sizeof(value)));
    return value;
}

// Read the real pack directory, as used by the import guard. Only decode
// the lossless sand sheet for the pixel comparison, never vendor a fixture.
GLuint load_sheet(const char *path) {
    std::ifstream in(path, std::ios::binary);
    assert(read<uint32_t>(in) == 0x43504447 && read<uint32_t>(in) == 3);
    in.seekg(24);
    const auto base = read<uint64_t>(in);
    in.seekg(read<uint64_t>(in));
    auto files = read<uint32_t>(in);
    GLuint sheet = 0;
    bool fog = false, cloud = false;
    while (files--) {
        std::string name(read<uint32_t>(in), '\0');
        assert(in.read(name.data(), name.size()));
        const auto offset = read<uint64_t>(in), bytes = read<uint64_t>(in);
        auto digest = read<std::array<uint8_t, 16>>(in);
        read<uint32_t>(in);
        if (name.find(".godot/imported/sand_cloud.png-") == std::string::npos &&
                name.find(".godot/imported/fog_sheet_") == std::string::npos) continue;
        const auto next = in.tellg();
        in.seekg(base + offset + 8);
        const int w = read<uint32_t>(in), h = read<uint32_t>(in);
        const auto kind = identify(w, h, digest.data());
        digest[0] ^= 1;
        assert(identify(w, h, digest.data()) == NONE);
        if (kind == SAND) {
            in.seekg(base + offset + 56);
            Image payload(bytes - 56);
            assert(in.read(reinterpret_cast<char *>(payload.data()), payload.size()));
            int width = 0, height = 0;
            auto *rgba = WebPDecodeRGBA(payload.data(), payload.size(), &width, &height);
            assert(rgba && width == w && height == h);
            glGenTextures(1, &sheet);
            glBindTexture(GL_TEXTURE_2D, sheet);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            WebPFree(rgba);
        }
        fog |= kind == FOG;
        cloud |= kind == CLOUD;
        in.seekg(next);
    }
    assert(sheet && fog && cloud);
    return sheet;
}

void policy() {
    // The Insatiable's 400-particle background after the full pack's 4:1 reduction.
    const float sand = area(SAND, 4, 1, false, 100, 20, .5f, 1.25f, 1.5f * 2);
    assert(worthwhile(sand, 1920, 1080));
    assert(!worthwhile(sand, 4096, 2160));
    assert(!worthwhile(area(SAND, 4, 1, false, 38, 1, .1f, .3f, 2), 1920, 1080));
    assert(!area(SAND, 1, 4, false, 100, 20, .5f, 1.25f, 3));
    assert(!area(SAND, 4, 1, true, 100, 20, .5f, 1.25f, 3));
    assert(!area(SAND, 4, 1, false, 100, .25, .5f, 1.25f, 3));
    assert(!area(FOG, 1, 3, true, 2, 120, .3f, .4f, 1));
    assert(worthwhile(area(FOG, 1, 3, true, 60, 120, .3f, .4f, 1), 1920, 1080));
    const float a = area(CLOUD, 1, 7, true, 40, 400, 2, 2.4f, 1);
    const float b = area(CLOUD, 1, 7, true, 40, 400, 1.8f, 2, 1);
    assert(!worthwhile(a, 1920, 1080) && worthwhile(a + b, 1920, 1080));
}

GLuint particles() {
    const GLuint vs = Sts2FxBuffer::compile(GL_VERTEX_SHADER, R"(#version 300 es
out highp vec2 uv;
uniform float orientation;
uniform float shift;
void main() {
    vec2 p = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    uv = vec2((p.x + float(gl_InstanceID % 4)) * 0.25, p.y);
    vec2 center = vec2(0.09 * float(gl_InstanceID % 8) - 0.4, 0.28 + shift);
    gl_Position = vec4(((p - 0.5) * 1.1 + center) * vec2(1.0, orientation), 0.0, 1.0);
})");
    const GLuint fs = Sts2FxBuffer::compile(GL_FRAGMENT_SHADER, R"(#version 300 es
in highp vec2 uv;
uniform mediump sampler2D sheet;
uniform highp vec4 tint;
out highp vec4 result;
void main() { result = vec4(tint.rgb, texture(sheet, uv).a * tint.a); }
)");
    assert(vs && fs);
    GLuint program = glCreateProgram();
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    GLint ok;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    assert(ok);
    glDeleteShader(vs);
    glDeleteShader(fs);
    return program;
}

GLint state(GLenum name) {
    GLint value;
    glGetIntegerv(name, &value);
    return value;
}

void run(GLuint sheet) {
    const GLuint program = particles();
    GLuint fbo[2], rb[2];
    glGenFramebuffers(2, fbo);
    glGenRenderbuffers(2, rb);
    for (int i = 0; i < 2; ++i) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[i]);
        glBindRenderbuffer(GL_RENDERBUFFER, rb[i]);
        glRenderbufferStorageMultisample(GL_RENDERBUFFER, i ? 4 : 0, GL_RGB10_A2, 800, 480);
        glFramebufferRenderbuffer(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, rb[i]);
        assert(glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    }
    glEnable(GL_BLEND);
    glDisable(GL_DITHER);
    Sts2FxBuffer buffer;
    assert(!buffer.begin(800, 480, false, 1));
    assert(GLuint(state(GL_DRAW_FRAMEBUFFER_BINDING)) == fbo[1] && !buffer.target);
    uint64_t frame = 2;
    for (bool direct : {false, true}) {
        const GLuint dst = direct ? 0 : fbo[0];
        const int w = direct ? 793 : 800, h = direct ? 471 : 480;
        for (bool add : {false, true, false}) {
            auto draw = [&](bool reduced) {
                const GLuint reader = direct ? fbo[0] : 0;
                glBindFramebuffer(GL_READ_FRAMEBUFFER, reader);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, dst);
                glViewport(0, 0, w, h);
                glClearColor(.04f, .10f, .22f, .67f);
                glClear(GL_COLOR_BUFFER_BIT);
                glUseProgram(program);
                glBindTexture(GL_TEXTURE_2D, sheet);
                glBlendFuncSeparate(GL_SRC_ALPHA, add ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
                if (reduced) {
                    assert(buffer.begin(w, h, add, frame++));
                    GLint vp[4];
                    glGetIntegerv(GL_VIEWPORT, vp);
                    assert(vp[2] == (w+1)/2 && vp[3] == (h+1)/2);
                    assert(GLuint(state(GL_TEXTURE_BINDING_2D)) == sheet);
                    assert(GLuint(state(GL_DRAW_FRAMEBUFFER_BINDING)) == buffer.target);
                }
                glUniform1f(glGetUniformLocation(program, "orientation"), direct ? -1.f : 1.f);
                glUniform1f(glGetUniformLocation(program, "shift"), 0.f);
                glUniform4f(glGetUniformLocation(program, "tint"), .68f, .34f, .1f, .21f);
                glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, 8);
                glUniform1f(glGetUniformLocation(program, "shift"), -.19f);
                glUniform4f(glGetUniformLocation(program, "tint"), .19f, .3f, .71f, .42f);
                glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, 5);
                if (reduced) buffer.composite();
                assert(GLuint(state(GL_DRAW_FRAMEBUFFER_BINDING)) == dst);
                assert(GLuint(state(GL_READ_FRAMEBUFFER_BINDING)) == reader);
                assert(state(GL_BLEND_SRC_RGB) == GL_SRC_ALPHA && state(GL_BLEND_DST_RGB) == (add ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA));
                // Same shader, texture and blend as the last layer, now full resolution.
                glUseProgram(program);
                glBindTexture(GL_TEXTURE_2D, sheet);
                glUniform1f(glGetUniformLocation(program, "shift"), -.9f);
                glUniform4f(glGetUniformLocation(program, "tint"), .11f, .9f, .2f, .65f);
                glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, 2);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, dst);
                Image pixels(w*h*4);
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
                assert(glGetError() == GL_NO_ERROR);
                return pixels;
            };
            const auto full = draw(false), half = draw(true);
            unsigned error = 0, changed = 0;
            for (size_t i = 0; i < full.size(); i += 4) {
                changed += full[i] > 32;
                for (int c = 0; c < 3; ++c) error += std::abs(full[i+c] - half[i+c]);
                assert(full[i+3] == half[i+3]);
            }
            const double mean = double(error) / (3*w*h);
            std::printf("FX %s %s: RGB mean absolute error %.3f/255\n", direct ? "window" : "RGB10_A2", add ? "add" : "mix", mean);
            assert(changed > 10000 && mean < 1.6);
        }
    }
    glUseProgram(0);
    glDeleteProgram(program);
    glDeleteFramebuffers(2, fbo);
    glDeleteRenderbuffers(2, rb);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 2);
    policy();
    const EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    constexpr EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLConfig config;
    EGLint count;
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    constexpr EGLint size[] = {EGL_WIDTH, 800, EGL_HEIGHT, 480, EGL_NONE};
    const auto surface = eglCreatePbufferSurface(display, config, size);
    constexpr EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    const auto context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    const GLuint sheet = load_sheet(argv[1]);
    run(sheet);
    glDeleteTextures(1, &sheet);
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(display, surface);
    eglDestroyContext(display, context);
    eglTerminate(display);
}
