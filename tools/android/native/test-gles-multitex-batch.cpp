// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. Pass drivers/gles3/shaders.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_multitex.h"
#include "sts2_opaque_tiles.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <fstream>
#include <iterator>
#include <string>
#include <vector>

namespace {
constexpr int width = 112, height = 80;
using Pixel = std::array<uint8_t, 4>;
using Pixels = std::vector<Pixel>;

// Compile the actual canvas template, including the indexed-quad vertex stage.
GLuint canvas(const std::string &root, bool multi) {
    const GLuint id = glCreateProgram();
    std::ifstream input(root + "/canvas.glsl");
    assert(input);
    std::string prefix = "#version 300 es\nprecision highp float;\nprecision highp int;\n"
                         "#define DISABLE_LIGHTING\n#define STS2_PLAIN_RECT\n#define STS2_DIRECT_WINDOW\n"
                         "#define MAX_GLOBAL_SHADER_UNIFORMS 256\n";
    if (multi) prefix += "#define STS2_MULTITEX\n";
    std::string code, line;
    auto attach = [&](GLenum stage) {
        const GLuint shader = glCreateShader(stage);
        const char *source = code.c_str();
        glShaderSource(shader, 1, &source, nullptr);
        glCompileShader(shader);
        GLint ok;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char message[2048];
            glGetShaderInfoLog(shader, sizeof(message), nullptr, message);
            std::fprintf(stderr, "%s\n", message);
        }
        assert(ok);
        glAttachShader(id, shader);
        glDeleteShader(shader);
    };
    while (std::getline(input, line)) {
        if (line == "#[vertex]") { code = prefix; continue; }
        if (line == "#[fragment]") { attach(GL_VERTEX_SHADER); code = prefix; continue; }
        if (code.empty() || line == "#GLOBALS" || line == "#MATERIAL_UNIFORMS" || line.find("#CODE :") == 0) continue;
        if (line.find("#include \"") == 0) {
            std::ifstream included(root + "/" + line.substr(10, line.size() - 11));
            assert(included);
            code.append(std::istreambuf_iterator<char>(included), {});
            code += '\n';
        } else {
            code += line + '\n';
        }
    }
    attach(GL_FRAGMENT_SHADER);
    glLinkProgram(id);
    GLint linked;
    glGetProgramiv(id, GL_LINK_STATUS, &linked);
    assert(linked);
    glUniformBlockBinding(id, glGetUniformBlockIndex(id, "CanvasData"), 0);
    glUseProgram(id);
    glUniform1i(glGetUniformLocation(id, "color_texture"), 0);
    if (multi) {
        for (int i = 1; i < 4; ++i) {
            auto name = "sts2_rect_" + std::to_string(i);
            const GLint loc = glGetUniformLocation(id, name.c_str());
            assert(loc >= 0);
            glUniform1i(loc, i);
        }
    }
    return id;
}

struct Row {
    float world[6] = {1, 0, 0, 1};
    float pixel[2] = {};
    float modulation[4] = {1, .875f, 1, .8f};
    float msdf[4] = {};
    float dst_rect[4] = {0, 0, 74, 54};
    float src_rect[4] = {.125f, .125f, .75f, .75f};
    uint32_t pad_flags_offset[4] = {};
    uint32_t lights[4] = {};
};
static_assert(sizeof(Row) == 128);
struct Draw {
    GLuint *direct_texture = nullptr;
    uint32_t start = 0, instance_count = 1, instance_buffer_index = 2;
    GLenum filter = GL_LINEAR;
    int clip = 0;
    Sts2MultiTex::Tag sts2_multi = {true};
};

void boundaries() {
    // Never let a rollover, a nonresident row or a different clip be
    // absorbed by its neighbors. The fifth distinct image starts a new run.
    GLuint images[5] = {};
    Draw b[11];
    Row rows[9];
    for (unsigned i = 0; i < 11; ++i) {
        b[i].start = 5 + i;
        b[i].direct_texture = &images[i % 5];
    }
    b[0].instance_buffer_index = 1;
    b[2].clip = 1;
    b[4].sts2_multi.ordinary = false;
    Sts2MultiTex::plan(b, 11, rows, 2, 6, 9, [](const Draw &d) { return d.direct_texture != nullptr; });
    for (unsigned i = 0; i < 11; ++i) assert(b[i].sts2_multi.extra == (i == 5 ? 3 : 0));
    assert(rows[4].lights[0] == 0 && rows[7].lights[0] == 3 && rows[8].lights[0] == 0);

    // A row gap and a truncated final range must split runs, even when
    // the first row would fit. No row outside the submitted tail may change.
    Draw spans[5];
    const unsigned starts[] = {7, 9, 12, 13, 14};
    for (unsigned i = 0; i < 5; ++i) {
        spans[i].start = starts[i];
        spans[i].direct_texture = &images[i];
    }
    spans[0].instance_count = spans[1].instance_count = spans[4].instance_count = 2;
    Row ranges[9];
    ranges[7].lights[0] = ranges[8].lights[0] = 17;
    Sts2MultiTex::plan(spans, 5, ranges, 2, 7, 8, [](const Draw &) { return true; });
    assert(spans[0].sts2_multi.extra == 1 && Sts2MultiTex::instances(spans) == 4);
    assert(ranges[2].lights[0] == 1 && ranges[3].lights[0] == 1);
    assert(spans[2].sts2_multi.extra == 1 && Sts2MultiTex::instances(spans + 2) == 2);
    assert(ranges[7].lights[0] == 17 && ranges[8].lights[0] == 17);

    // A hidden member must still be consumed by the existing reverse sweep.
    Sts2Opaque::Sweep sweep;
    const Sts2Opaque::View view = {512, 512, 1, 1, 0, 0};
    const Sts2Opaque::Tiles full = {{{0, 0, 32, 32}}, 1};
    Row cover;
    cover.modulation[3] = 1;
    cover.dst_rect[2] = cover.dst_rect[3] = 400;
    sweep.record(8, view, &cover, 1, &full, 256, 256);
    cover.dst_rect[2] = cover.dst_rect[3] = 200;
    cover.world[4] = cover.world[5] = 50;
    sweep.record(7, view, &cover, 1, nullptr, 0, 0);
    assert(!sweep.pending_through(6) && sweep.pending_through(8));
    assert(sweep.take(7)->hidden() && !sweep.pending_through(8));
}

void exercise(const std::string &root) {
    const GLuint plain = canvas(root, false), combined = canvas(root, true);
    GLuint textures[5], vao, buffers[3];
    glGenTextures(5, textures);
    auto upload = [&](unsigned index, bool update) {
        const int w = 12 + 3 * index, h = 20 - 2 * index;
        Pixels page;
        for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
            page.push_back({uint8_t(update ? 255 : 40 * index), uint8_t(9*x), uint8_t(12*y), uint8_t(110 + (x+y)%6*20)});
        }
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, textures[index]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (update) glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, page.data());
        else glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, page.data());
    };
    for (unsigned i = 0; i < 5; ++i) upload(i, false);
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glGenBuffers(3, buffers);
    float ubo[1024] = {};
    ubo[0] = ubo[5] = ubo[10] = ubo[15] = ubo[26] = ubo[31] = 1;
    ubo[16] = 2.f / width;
    ubo[21] = 2.f / height;
    ubo[28] = ubo[29] = -1;
    std::fill_n(ubo + 48, 4, 1.f);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, buffers[0]);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(ubo), ubo, GL_STATIC_DRAW);
    const GLuint indices[] = {0, 1, 2, 2, 3, 0};
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[1]);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER, sizeof(indices), indices, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, buffers[2]);
    for (int a = 8; a <= 15; ++a) {
        glEnableVertexAttribArray(a);
        glVertexAttribDivisor(a, 1);
    }
    glViewport(0, 0, width, height);
    glDisable(GL_DITHER);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
    glClearColor(.1f, .15f, .2f, 1);
    const unsigned order[] = {0, 1, 2, 3, 0, 2, 4, 0};
    bool updated = false, clipped = false, filter_change = false, grouped = false;
    unsigned window = 0;
    GLenum filter = GL_LINEAR;
    auto render = [&](bool power, bool stock, int units, bool reject, unsigned expected_draws) {
        Draw draws[8];
        Row rows[16];
        unsigned used = 0;
        for (unsigned i = 0; i < 8; ++i) {
            auto &d = draws[i];
            d.direct_texture = &textures[order[i]];
            d.start = 9 + used;
            d.instance_count = grouped ? 1 + i % 3 : 1;
            d.filter = filter_change && i == 1 ? GL_NEAREST : filter;
            d.clip = clipped && i >= 3;
            auto &r = rows[used++];
            r.world[4] = 2.25f + 4 * i;
            r.world[5] = 3.5f + 6 * (i % 4);
            r.pixel[0] = 1.f / (12 + 3 * order[i]);
            r.pixel[1] = 1.f / (20 - 2 * order[i]);
            if (i & 1) r.src_rect[2] *= -1;
            if (i & 2) r.src_rect[3] *= -1;
            r.modulation[0] -= i * .04f;
            if (grouped) {
                // Tilted cards, followed by additional sprites with independent
                // transforms, flipped UVs and alpha. Preserve their overlap order.
                r.world[0] = r.world[3] = .96f;
                r.world[1] = .28f;
                r.world[2] = -.28f;
                for (unsigned j = 1; j < d.instance_count; ++j) {
                    auto &other = rows[used++];
                    other = r;
                    other.world[1] = -.22f;
                    other.world[2] = .22f;
                    other.world[4] += 7.f * j;
                    other.modulation[3] = .5f;
                    other.src_rect[2] *= -1;
                }
            }
        }
        if (Sts2MultiTex::enabled(power, stock, true, units)) {
            Sts2MultiTex::plan(draws, 8, rows, 2, 9, used, [&](const Draw &d) {
                return !updated || d.direct_texture != &textures[3];
            });
        }
        glBufferData(GL_ARRAY_BUFFER, used * sizeof(Row), rows, GL_STREAM_DRAW);
        glDisable(GL_SCISSOR_TEST);
        glClear(GL_COLOR_BUFFER_BIT);
        unsigned calls = 0;
        bool aux_initialized = false;
        for (unsigned i = 0; i < 8;) {
            const auto &d = draws[i];
            const unsigned n = reject ? 1 : 1 + d.sts2_multi.extra;
            if (d.clip) {
                glEnable(GL_SCISSOR_TEST);
                glScissor(30, 7, 44, 46);
            }
            auto bind = [&](unsigned unit, const GLuint *tex) {
                glActiveTexture(GL_TEXTURE0 + unit);
                glBindTexture(GL_TEXTURE_2D, *tex);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, d.filter);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, d.filter);
            };
            bind(0, d.direct_texture);
            if (n > 1) Sts2MultiTex::bind_aux(&d, aux_initialized, bind);
            GLuint program = n > 1 ? combined : plain;
            glUseProgram(program);
            glUniform1ui(glGetUniformLocation(program, "batch_flags"), window);
            for (int a = 8; a <= 15; ++a) {
                auto offset = reinterpret_cast<void *>((d.start - 9) * sizeof(Row) + (a - 8) * 16);
                if (a < 14) glVertexAttribPointer(a, 4, GL_FLOAT, GL_FALSE, sizeof(Row), offset);
                else glVertexAttribIPointer(a, 4, GL_UNSIGNED_INT, sizeof(Row), offset);
            }
            const unsigned instances = n > 1 ? Sts2MultiTex::instances(&d) : d.instance_count;
            glDrawElementsInstanced(GL_TRIANGLES, 6, GL_UNSIGNED_INT, nullptr, instances);
            i += n;
            ++calls;
        }
        assert(calls == expected_draws);
        Pixels result(width * height);
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, result.data());
        assert(glGetError() == GL_NO_ERROR);
        assert(result[width*40+54] != result[0]);
        return result;
    };
    auto reference = [&] { return render(false, true, 16, false, 8); };
    for (bool multiple : {false, true}) for (auto f : {GL_LINEAR, GL_NEAREST}) for (unsigned flip : {0u, 1u << 14}) {
        grouped = multiple;
        filter = f;
        window = flip;
        const auto baseline = reference();
        assert(render(true, true, 16, false, 2) == baseline);
        assert(render(true, false, 16, false, 8) == baseline);
        assert(render(true, true, 10, false, 8) == baseline);
        assert(render(true, true, 16, true, 8) == baseline);
        clipped = true;
        const auto scissored = reference();
        assert(scissored != baseline && render(true, true, 16, false, 2) == scissored);
        clipped = false;
    }
    filter = GL_LINEAR;
    for (bool multiple : {false, true}) {
        grouped = multiple;
        filter_change = true;
        assert(render(true, true, 16, false, 3) == reference());
        filter_change = false;
        const auto before = reference();
        upload(3, true);
        updated = true;
        const auto after = reference();
        assert(before != after && render(true, true, 16, false, 3) == after);
        upload(3, false);
        updated = false;
    }
    glUseProgram(0);
    glDeleteProgram(plain);
    glDeleteProgram(combined);
    glDeleteVertexArrays(1, &vao);
    glDeleteBuffers(3, buffers);
    glDeleteTextures(5, textures);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 2);
    boundaries();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint pbuffer[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pbuffer);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    exercise(argv[1]);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    std::puts("PASS: canvas multi-texture order, UV, clip, update, capacity, power and stock gates.");
}
