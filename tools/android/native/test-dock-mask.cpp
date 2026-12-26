// Run with EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 and the patched
// drivers/gles3/shaders directory. Exercise both CLIP_AND_DRAW passes with
// additive children crossing transparent holes and extending beyond the art.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_alpha_geometry.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {
constexpr int w = 512, h = 192, tw = 4 * w, th = 4 * h;
using Pixel = std::array<uint8_t, 4>;
using Image = std::vector<Pixel>;
struct Instance {
    float msdf[4] = {};
    float dst_rect[4] = {0, 0, w, h};
    float src_rect[4] = {0, 0, 1, 1};
};

GLuint canvas(const std::string &root, bool clip) {
    std::ifstream input(root + "/canvas.glsl");
    assert(input);
    const std::string prefix = "#version 300 es\nprecision highp float;\nprecision highp int;\n"
        "#define MAX_GLOBAL_SHADER_UNIFORMS 256\n#define DISABLE_LIGHTING\n" +
        std::string(clip ? "#define SCREEN_UV_USED\n" : "#define STS2_PLAIN_RECT\n");
    GLuint program = glCreateProgram();
    std::string line, code;
    auto attach = [&](GLenum stage) {
        GLuint shader = glCreateShader(stage);
        const char *p = code.c_str();
        glShaderSource(shader, 1, &p, nullptr);
        glCompileShader(shader);
        GLint ok;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char log[2048];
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
        if (clip && line == "#CODE : FRAGMENT") code += "color.rgb = textureLod(color_buffer, screen_uv, 0.0).rgb;\n";
        if (code.empty() || line == "#GLOBALS" || line == "#MATERIAL_UNIFORMS" || line.find("#CODE :") == 0) continue;
        if (line.find("#include \"") == 0) {
            std::ifstream included(root + "/" + line.substr(10, line.size() - 11));
            assert(included);
            code.append(std::istreambuf_iterator<char>(included), {});
            code += '\n';
        } else code += line + '\n';
    }
    attach(GL_FRAGMENT_SHADER);
    glLinkProgram(program);
    GLint ok;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    assert(ok);
    glUniformBlockBinding(program, glGetUniformBlockIndex(program, "CanvasData"), 0);
    return program;
}

void exercise(const std::string &root) {
    Image mask(tw * th, Pixel{243, 198, 17, 0});
    for (int y = 0; y < th; ++y) for (int x = 0; x < tw; ++x) {
        if (y < 130 + x / 16 || y >= 630 - x / 32) mask[y * tw + x][3] = x < tw / 2 ? 255 : 105;
    }
    const auto shape = Sts2Alpha::measure(mask.front().data(), mask.size() * 4, tw, th);
    assert(!shape.Bounds::active() && !shape.bands.empty()); // Full bounding box, sparse inside.
    Instance rows[64];
    auto count = shape.expand(rows, 64, true);
    assert(count > 1);
    float area = 0;
    for (const auto &b : shape.bands) area += (b.right - b.left) * (b.bottom - b.top);
    assert(area < .6f);
    GLuint plain = canvas(root, false), clip = canvas(root, true);
    glUseProgram(clip);
    glUniform1i(glGetUniformLocation(clip, "color_buffer"), 1);
    GLuint fbo[2], tex[4], vao, buf[2];
    glGenFramebuffers(2, fbo);
    glGenTextures(4, tex);
    const Pixel light{180, 64, 160, 128};
    for (int i = 0; i < 4; ++i) {
        glBindTexture(GL_TEXTURE_2D, tex[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, i == 2 ? GL_LINEAR : GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, i == 2 ? GL_LINEAR : GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (i < 2) {
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGB10_A2, w, h);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[i], 0);
            assert(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
        } else glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, i == 2 ? tw : 1, i == 2 ? th : 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, i == 2 ? mask.data() : &light);
    }
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glGenBuffers(2, buf);
    float ubo[1024] = {};
    ubo[0] = ubo[5] = ubo[10] = ubo[15] = ubo[26] = ubo[31] = 1;
    ubo[16] = 2.f / w;
    ubo[21] = 2.f / h;
    ubo[28] = ubo[29] = -1;
    std::fill_n(ubo + 48, 4, 1.f);
    ubo[52] = 1.f / w;
    ubo[53] = 1.f / h;
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, buf[0]);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(ubo), ubo, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, buf[1]);
    glVertexAttrib4f(8, 1, 0, 0, 1);
    glVertexAttrib4f(9, 0, 0, 1.f / tw, 1.f / th);
    glVertexAttrib4f(10, 1, 1, 1, .875f);
    for (int i = 0; i < 3; ++i) {
        glEnableVertexAttribArray(11 + i);
        glVertexAttribPointer(11 + i, 4, GL_FLOAT, GL_FALSE, sizeof(Instance), reinterpret_cast<void *>(16 * i));
        glVertexAttribDivisor(11 + i, 1);
    }
    glViewport(0, 0, w, h);
    glEnable(GL_BLEND);
    auto draw = [&](GLuint program, GLuint texture, const Instance *instances, unsigned n) {
        glUseProgram(program);
        glBindTexture(GL_TEXTURE_2D, texture);
        glBufferData(GL_ARRAY_BUFFER, n * sizeof(Instance), instances, GL_STREAM_DRAW);
        glDrawArraysInstanced(GL_TRIANGLE_FAN, 0, 4, n);
    };
    auto pixels = [] {
        Image image(w * h);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, image.data());
        assert(glGetError() == GL_NO_ERROR);
        return image;
    };
    auto render = [&](bool sparse, int offset) {
        Instance full, child;
        child.dst_rect[0] = offset;
        child.dst_rect[2] = w / 2;
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
        glClearColor(.08f, .17f, .28f, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[1]);
        glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[1]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        draw(plain, tex[2], sparse ? rows : &full, sparse ? count : 1);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE);
        draw(plain, tex[3], &child, 1);
        auto back = pixels();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
        glActiveTexture(GL_TEXTURE1);
        glBindTexture(GL_TEXTURE_2D, tex[1]);
        glActiveTexture(GL_TEXTURE0);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
        draw(clip, tex[2], sparse ? rows : &full, sparse ? count : 1);
        return std::array<Image, 2>{std::move(back), pixels()};
    };
    const auto first = render(false, -8), second = render(false, w / 2);
    assert(first == render(true, -8) && second == render(true, w / 2));
    assert(first[1][8] != second[1][8] && first[1][w - 8] != second[1][w - 8]);
    const int gap = w * h / 2 + 8;
    assert(first[0][gap] != second[0][gap] && first[1][gap] == second[1][gap]);
    std::printf("PASS: mixed dock mask, %.1f%% parent coverage, matching backbuffer and composition.\n", area * 100);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 2);
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, context));
    exercise(argv[1]);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglTerminate(display);
}
