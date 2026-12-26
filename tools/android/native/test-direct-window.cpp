// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./test-direct-window <patched drivers/gles3/shaders>
#include "sts2_direct_window.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

namespace {
namespace Window = Sts2DirectWindow;
constexpr int w = 79, h = 57;
using Pixel = std::array<unsigned char, 4>;
using Image = std::array<Pixel, w * h>;

void gates() {
    struct Size { int x, y; };
    struct {
        struct { bool attached = false; bool is_null() const { return !attached; } } parent;
        bool use_xr = false, viewport_render_direct_to_screen = false, transparent_bg = false, use_hdr_2d = false;
        int viewport_to_screen = 0, view_count = 1, clear_mode = 0, msaa_2d = 0, msaa_3d = 0;
        float scaling_3d_scale = 1;
        Size size{w, h};
        struct { Size position{0, 0}, size{w, h}; } viewport_to_screen_rect;
    } vp;
    auto can = [&] { return Window::eligible(vp, true, 0, 0, 0); };
    assert(can() && !Window::eligible(vp, false, 0, 0, 0));
    for (auto *value : {&vp.use_xr, &vp.parent.attached, &vp.viewport_render_direct_to_screen, &vp.transparent_bg, &vp.use_hdr_2d}) {
        *value = true;
        assert(!can());
        *value = false;
    }
    for (auto *value : {&vp.viewport_to_screen, &vp.view_count, &vp.clear_mode, &vp.msaa_2d, &vp.msaa_3d,
                        &vp.size.x, &vp.size.y, &vp.viewport_to_screen_rect.position.x, &vp.viewport_to_screen_rect.position.y}) {
        ++*value;
        assert(!can());
        --*value;
    }
    vp.scaling_3d_scale = 0.8f;
    assert(!can());
}

// Compile the actual instanced rectangle template. The second material
// samples the group via SCREEN_UV with an asymmetric swizzle.
GLuint canvas(const std::string &root, bool screen) {
    std::ifstream input(root + "/canvas.glsl");
    assert(input);
    GLuint program = glCreateProgram();
    std::string prefix = "#version 300 es\nprecision highp float;\nprecision highp int;\n"
                         "#define DISABLE_LIGHTING\n#define MAX_GLOBAL_SHADER_UNIFORMS 256\n#define STS2_DIRECT_WINDOW\n";
    if (screen) prefix += "#define SCREEN_UV_USED\n";
    std::string line, code;
    auto attach = [&](GLenum stage) {
        auto shader = glCreateShader(stage);
        auto text = code.c_str();
        glShaderSource(shader, 1, &text, nullptr);
        glCompileShader(shader);
        GLint ok;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char log[4096];
            glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
            std::fprintf(stderr, "%s\n", log);
        }
        assert(ok);
        glAttachShader(program, shader);
        glDeleteShader(shader);
    };
    while (std::getline(input, line)) {
        if (line == "#[vertex]") { code = prefix; continue; }
        if (line == "#[fragment]") { attach(GL_VERTEX_SHADER); code = prefix; continue; }
        if (line == "#CODE : FRAGMENT" && screen) code += "color.rgb = textureLod(color_buffer, screen_uv, 0.0).gbr;\n";
        if (code.empty() || line == "#GLOBALS" || line == "#MATERIAL_UNIFORMS" || line.find("#CODE :") == 0) continue;
        if (line.find("#include \"") == 0) {
            std::ifstream inc(root + "/" + line.substr(10, line.size() - 11));
            assert(inc);
            code.append(std::istreambuf_iterator<char>(inc), {});
            code += '\n';
        } else code += line + '\n';
    }
    attach(GL_FRAGMENT_SHADER);
    glLinkProgram(program);
    GLint ok;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    assert(ok);
    glUniformBlockBinding(program, glGetUniformBlockIndex(program, "CanvasData"), 0);
    glUseProgram(program);
    glUniform1i(glGetUniformLocation(program, "color_buffer"), 1);
    return program;
}

Image read(GLuint fbo) {
    glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
    Image pixels;
    glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    assert(glGetError() == GL_NO_ERROR);
    return pixels;
}

void same(const Image &a, const Image &b, bool flipped) {
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) for (int i = 0; i < 4; ++i) {
        const int delta = a[y * w + x][i] - b[(flipped ? h - 1 - y : y) * w + x][i];
        assert(std::abs(delta) <= 2); // 8-bit window vs 10-bit intermediate.
    }
}

void test(const std::string &root) {
    const GLuint plain = canvas(root, false), screen = canvas(root, true);
    GLuint textures[3], fbos[2], ubo;
    glGenFramebuffers(2, fbos);
    glGenTextures(3, textures);
    for (int i = 0; i < 3; ++i) {
        glBindTexture(GL_TEXTURE_2D, textures[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        if (i != 2) {
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGB10_A2, w, h);
            glBindFramebuffer(GL_FRAMEBUFFER, fbos[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, textures[i], 0);
            assert(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
        } else {
            const Pixel white{255,255,255,255};
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, white.data());
        }
    }
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, textures[1]);
    glActiveTexture(GL_TEXTURE0);
    float data[1024]{};
    data[0] = data[5] = data[10] = data[15] = data[26] = data[31] = 1;
    data[16] = 2.f / w; data[21] = 2.f / h; data[28] = data[29] = -1;
    std::fill_n(data + 48, 4, 1.f);
    data[52] = 1.f / w; data[53] = 1.f / h;
    std::memcpy(data + 66, &h, sizeof(h));
    glGenBuffers(1, &ubo);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(data), data, GL_STATIC_DRAW);
    glViewport(0, 0, w, h);
    glDisable(GL_DITHER);
    glVertexAttrib4f(8, 1, 0, 0, 1);
    glVertexAttrib4f(9, 0, 0, 1, 1);
    glVertexAttrib4f(11, 0, 0, 0, 0);
    glVertexAttrib4f(13, 0, 0, 1, 1);
    glVertexAttribI4ui(14, 0, 0, 0, 0);
    auto rect = [&](GLuint shader, bool direct, int x, int y, int width, int height, float r, float g, float b) {
        glUseProgram(shader);
        glUniform1ui(glGetUniformLocation(shader, "batch_flags"), direct ? Window::BATCH_FLAG : 0);
        glVertexAttrib4f(10, r, g, b, 1);
        glVertexAttrib4f(12, x, y, width, height);
        glDrawArrays(GL_TRIANGLE_FAN, 0, 4);
    };
    auto scene = [&](bool direct) {
        GLuint front = direct ? 0 : fbos[0];
        glBindFramebuffer(GL_FRAMEBUFFER, fbos[1]);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glBindFramebuffer(GL_FRAMEBUFFER, front);
        glClearColor(.1f, .2f, .4f, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glEnable(GL_SCISSOR_TEST);
        glScissor(7, Window::scissor_y(direct ? h : 0, 9, 16), 34, 16);
        rect(plain, direct, 0, 2, 63, 16, 1, 0, 0);
        glDisable(GL_SCISSOR_TEST);
        if (direct) Window::copy(fbos[1], h, 6, 8, 45, 31);
        else {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbos[1]);
            glBlitFramebuffer(6, 8, 51, 39, 6, 8, 51, 39, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        }
        // A group child is never drawn upside down, even on direct frames.
        rect(plain, false, 22, 27, 14, 8, 0, 1, 0);
        const Image group = read(fbos[1]);
        assert(group[2*w+26][0] == 0 && group[10*w+14][0] == 255 && group[29*w+27][1] == 255);
        glBindFramebuffer(GL_FRAMEBUFFER, front);
        rect(screen, direct, 6, 8, 45, 31, 1, 1, 1);
        rect(plain, direct, 45, 42, 11, 7, 1, 1, 0);
        return read(front);
    };
    struct Target {
        GLuint fbo;
        struct { int x = w, y = h; } size{};
        bool sts2_window_active = false, sts2_window_dirty = false, sts2_window_exposed = false;
    } rt{fbos[0]}, late{fbos[0]};
    int repaints = 0;
    auto repaint = [&] { ++repaints; scene(false); };
    const auto reference = scene(false);
    assert(reference[10*w+14][2] == 255 && reference[29*w+27][0] == 255 && reference[45*w+50][1] == 255);
    {
        Window::Step step;
        assert(!Window::begin(step, w + 1, h));
        assert(Window::begin(step, w, h));
        glBindFramebuffer(GL_FRAMEBUFFER, fbos[0]);
        glClearColor(1, 0, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        const auto direct = scene(true);
        same(reference, direct, true);
        assert(read(fbos[0])[10*w+14][0] == 255); // No implicit copy to root.
        rt.sts2_window_active = true;
        assert(Window::present(rt, 42) && !Window::present(rt, 42));
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbos[1]);
        glEnable(GL_SCISSOR_TEST);
        glScissor(2, 4, 3, 1);
        assert(!Window::snapshot(37, fbos[0], w, h));
        Window::expose(rt, 42, repaint);
        assert(!repaints && rt.sts2_window_exposed && !rt.sts2_window_dirty);
        GLint old_read, old_draw;
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &old_read);
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &old_draw);
        assert(GLuint(old_read) == fbos[1] && old_draw == 0 && glIsEnabled(GL_SCISSOR_TEST));
        glDisable(GL_SCISSOR_TEST);
        same(reference, read(fbos[0]), false);
        late.sts2_window_active = true;
        assert(Window::present(late, 43));
    }
    assert(eglSwapBuffers(eglGetCurrentDisplay(), eglGetCurrentSurface(EGL_DRAW)));
    assert(!Window::snapshot(43, fbos[0], w, h));
    glBindFramebuffer(GL_FRAMEBUFFER, fbos[0]);
    glClearColor(0, 0, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    Window::expose(late, 43, repaint);
    Window::expose(late, 43, repaint);
    assert(repaints == 1 && late.sts2_window_exposed && !late.sts2_window_dirty);
    same(reference, read(fbos[0]), false);
    glDeleteProgram(plain);
    glDeleteProgram(screen);
    glDeleteFramebuffers(2, fbos);
    glDeleteTextures(3, textures);
    glDeleteBuffers(1, &ubo);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 2);
    gates();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint dims[] = {EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, dims);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    test(argv[1]);
    assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT));
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    std::puts("PASS: direct default FBO, native canvas Y, scissor, group, screen read, first consumer and swap boundary.");
}
