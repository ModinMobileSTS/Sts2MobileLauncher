#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_present.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>

namespace {
constexpr int width = 73, height = 51;
using Pixels = std::array<unsigned char, width * height * 4>;

struct Size {
    int x, y;
    bool operator==(const Size &b) const { return x == b.x && y == b.y; }
};
struct Target {
    GLuint fbo;
    Size size{width, height};
    int view_count = 1, msaa = 0;
    bool hdr = false, direct_to_screen = false, is_transparent = false;
    GLenum color_internal_format = GL_RGB10_A2;
    struct {
        bool is_overridden = false;
    } overridden;
};
struct Window {
    struct {
        Size position{0, 0}, size{width, height};
    } dst_rect;
    struct {
        bool use_layer = false;
    } multi_view;
    struct {
        bool apply = false;
    } lens_distortion;
};

Pixels read() {
    Pixels pixels;
    glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    assert(glGetError() == GL_NO_ERROR);
    return pixels;
}

void test() {
    GLuint tex, fbo;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGB10_A2, width, height);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    assert(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
    glDisable(GL_DITHER);
    glEnable(GL_SCISSOR_TEST);
    for (int y = 0; y < height; ++y) {
        glScissor(0, y, width, 1);
        glClearColor(float(y) / (height - 1), .5f, 1.f - float(y) / (height - 1), 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    glScissor(5, 7, 13, 19);
    glClearColor(.8f, .2f, .36f, 1);
    glClear(GL_COLOR_BUFFER_BIT);
    glDisable(GL_SCISSOR_TEST);
    const Pixels before = read();
    Target rt{fbo};
    Window win;
    auto valid = [&] { return Sts2Present::eligible(rt, win, true, 0); };
    assert(!valid());
    Sts2PowerSaving::enable_textures();
    assert(valid() && !Sts2Present::eligible(rt, win, false, 0));
    for (bool *flag : {&rt.hdr, &rt.direct_to_screen, &rt.is_transparent, &rt.overridden.is_overridden,
                       &win.lens_distortion.apply, &win.multi_view.use_layer}) {
        *flag = true;
        assert(!valid());
        *flag = false;
    }
    for (int *value : {&win.dst_rect.position.x, &win.dst_rect.position.y, &win.dst_rect.size.x,
                       &win.dst_rect.size.y, &rt.msaa, &rt.view_count}) {
        ++*value;
        assert(!valid());
        --*value;
    }
    assert(valid());
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    for (GLuint old : {0u, fbo}) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, old);
        assert(Sts2Present::copy(fbo, width, height));
        GLint binding;
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &binding);
        assert(GLuint(binding) == old);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
        const Pixels after = read();
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width * 4; x++)
                assert(std::abs(int(before[y * width * 4 + x]) - int(after[(height - y - 1) * width * 4 + x])) <=
                       1);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
        assert(read() == before);
    }
    glDeleteFramebuffers(1, &fbo);
    glDeleteTextures(1, &tex);
}
} // namespace
int main() {
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,
                            EGL_PBUFFER_BIT,
                            EGL_RENDERABLE_TYPE,
                            EGL_OPENGL_ES3_BIT,
                            EGL_RED_SIZE,
                            8,
                            EGL_GREEN_SIZE,
                            8,
                            EGL_BLUE_SIZE,
                            8,
                            EGL_ALPHA_SIZE,
                            8,
                            EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint dims[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, dims);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    test();
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    std::puts("PASS: native window copy, Y flip, RGB10_A2 conversion, readback, restored binding and fallback.");
}
