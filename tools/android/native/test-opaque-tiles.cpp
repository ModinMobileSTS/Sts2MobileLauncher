// c++ -std=c++17 -O2 -I"$G/drivers/gles3/storage" -I"$G/platform/android" test-opaque-tiles.cpp -lEGL -lGLESv2
// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./a.out "$G/drivers/gles3/shaders" [*.astc.ctex ...]
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_alpha_geometry.h"
#include "sts2_opaque_tiles.h"
#include "sts2_direct_window.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {
using namespace Sts2Opaque;
constexpr int W = 1536, H = 768;
constexpr View view = { W, H, 1, 1, 0, 0 };
using Pixel = std::array<uint8_t, 4>;
using Image = std::vector<Pixel>;
struct Quad {
    float world[6] = {1, 0, 0, 1, 0, 0};
    float modulation[4] = {1, 1, 1, 1};
    float msdf[4] = {};
    float dst_rect[4] = {0, 0, W, H};
    float src_rect[4] = {0, 0, 1, 1};
};

// Compile the actual stock specialization, including its sparse-band lane.
GLuint canvas(const std::string &dir) {
    GLuint program = glCreateProgram();
    std::ifstream source(dir + "/canvas.glsl");
    const std::string pre = "#version 300 es\nprecision highp float;\nprecision highp int;\n"
        "#define MAX_GLOBAL_SHADER_UNIFORMS 256\n#define DISABLE_LIGHTING\n#define STS2_PLAIN_RECT\n#define STS2_DIRECT_WINDOW\n";
    std::string code, line;
    auto stage = [&](GLenum type) {
        GLuint shader = glCreateShader(type);
        const char *text = code.c_str();
        glShaderSource(shader, 1, &text, nullptr);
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
    assert(source);
    while (std::getline(source, line)) {
        if (line == "#[vertex]") { code = pre; continue; }
        if (line == "#[fragment]") { stage(GL_VERTEX_SHADER); code = pre; continue; }
        if (code.empty() || line == "#GLOBALS" || line == "#MATERIAL_UNIFORMS" || line.find("#CODE :") == 0) continue;
        if (line.find("#include \"") == 0) {
            std::ifstream inc(dir + "/" + line.substr(10, line.size() - 11));
            assert(inc);
            code.append(std::istreambuf_iterator<char>(inc), {});
            code += '\n';
        } else code += line + '\n';
    }
    stage(GL_FRAGMENT_SHADER);
    glLinkProgram(program);
    GLint ok;
    glGetProgramiv(program, GL_LINK_STATUS, &ok);
    assert(ok);
    glUniformBlockBinding(program, glGetUniformBlockIndex(program, "CanvasData"), 0);
    return program;
}

void reject_unsafe() {
    constexpr int w = 511, h = 269;
    Image img(w * h, {0, 0, 0, 255});
    auto data = img.front().data();
    assert(!measure(data, w * h * 4 - 1, w, h, 1).count);
    const Tiles solid = measure(data, w * h * 4, w, h, 1);
    assert(solid.count == 1 && solid.spans[0].x1 == GRID && solid.spans[0].y1 == GRID);
    for (int y = 0; y < h; ++y) img[y * w + w / 2][3] = 254;
    const auto split = measure(data, w * h * 4, w, h, 1);
    assert(split.count == 2);
    for (int i = 0; i < split.count; ++i) {
        const auto &s = split.spans[i];
        assert(s.x1 * w / GRID <= w / 2 || s.x0 * w / GRID > w / 2);
    }
    for (int side : {4, 8}) {
        using Block = std::array<uint8_t, 16>;
        const Block opaque = {252,253,255,255,255,255,255,255,0,0,0,0,0,0,255,255};
        std::vector<Block> blocks(((w+side-1)/side) * ((h+side-1)/side), opaque);
        auto check = [&]() { return measure(blocks.front().data(), blocks.size()*16, w, h, side); };
        assert(check().count == 1);
        blocks.back()[14] = 254;
        auto clipped = check();
        for (int i = 0; i < clipped.count; ++i) assert(clipped.spans[i].x1 < GRID || clipped.spans[i].y1 < GRID);
        Block b = opaque;
        b[2] = 1;
        assert(!solid_block(b.data()));
        b = opaque;
        b[1] |= 2; // HDR void extent.
        assert(!solid_block(b.data()));
        b = {};
        assert(!solid_block(b.data()));
        b[0] = 0x42; b[2] = 1; // 4x4 weights, one implicit-alpha RGB pair.
        assert(solid_block(b.data()));
        b[1] |= 0x80; // RGBA.
        assert(!solid_block(b.data()));
        b = {}; b[0] = 0x42; b[1] = 8; b[3] = 16; // Two RGB pairs with shared CEM.
        assert(solid_block(b.data()));
        b[3] = 24;
        assert(!solid_block(b.data()));
    }
    for (int mode = 0; mode < 6; ++mode) {
        Sweep sweep;
        Quad front, back;
        if (mode == 0) front.modulation[3] = .999f;
        if (mode == 1) front.world[1] = .001f;
        if (mode == 2) front.world[4] = NAN;
        if (mode == 3) front.src_rect[2] = 1.01f;
        sweep.record(1, view, &front, 1, mode == 4 ? nullptr : &solid, w, h);
        if (mode == 5) sweep.barrier();
        sweep.record(0, view, &back, 1, nullptr, w, h);
        assert(!sweep.take(0));
    }
    Sweep merged;
    Quad left, right, back;
    left.dst_rect[2] = right.dst_rect[2] = W / 2;
    right.dst_rect[0] = W / 2;
    merged.record(2, view, &right, 1, &solid, w, h);
    merged.record(1, view, &left, 1, &solid, w, h);
    merged.record(0, view, &back, 1, nullptr, w, h);
    const auto *cut = merged.take(0);
    assert(cut && cut->hidden());

    // Do not turn a zero-overdraw sparse draw into four scissored submissions.
    Sweep disjoint;
    Quad sparse[2];
    sparse[0].msdf[0] = .5f;
    sparse[0].msdf[2] = .75f;
    sparse[0].msdf[3] = 1;
    sparse[1].msdf[0] = .75f;
    sparse[1].msdf[2] = 1;
    sparse[1].msdf[3] = 1;
    disjoint.record(1, view, &left, 1, &solid, w, h);
    disjoint.record(0, view, sparse, 2, nullptr, w, h);
    assert(!disjoint.take(0));
    // A fractional canvas zoom is applied after the model transform.
    Sweep transformed;
    const View zoom = {W, H, .75f, .75f, 50.25f, 112.5f};
    transformed.record(1, zoom, &right, 1, &solid, w, h);
    transformed.record(0, zoom, sparse, 2, nullptr, w, h);
    cut = transformed.take(0);
    assert(cut && !cut->hidden() && cut->hole.l == 626 && cut->hole.r == 1202 && cut->hole.b == 113 && cut->hole.t == 688);
}

void exercise(int argc, char **argv) {
    GLuint program = canvas(argv[1]), tex[2], ubo, vao;
    glUseProgram(program);
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    float state[1024] = {};
    state[0] = state[5] = state[10] = state[15] = state[26] = state[31] = 1;
    state[16] = 2.f / W;
    state[21] = 2.f / H;
    state[28] = state[29] = -1;
    std::fill_n(state + 48, 4, 1.f);
    glGenBuffers(1, &ubo);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(state), state, GL_STATIC_DRAW);
    glViewport(0, 0, W, H);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
    glClearColor(.3f, .1f, .5f, 1);
    glVertexAttribI4ui(14, 0, 0, 0, 0);
    glGenTextures(2, tex);
    for (GLuint t : tex) {
        glBindTexture(GL_TEXTURE_2D, t);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }
    constexpr int bw = 512, bh = 256;
    Image background(bw * bh);
    for (int i = 0; i < bw * bh; ++i) background[i] = {uint8_t(i*31), uint8_t(i*13), uint8_t((i>>9)*7), 201};
    glBindTexture(GL_TEXTURE_2D, tex[0]);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, bw, bh, 0, GL_RGBA, GL_UNSIGNED_BYTE, background.data());
    Quad back;
    back.src_rect[0] = .125f;
    back.src_rect[2] = -.75f;
    back.modulation[3] = .87f;
    glBindTexture(GL_TEXTURE_2D, tex[1]);
    auto compare = [&](const Tiles &tiles, Quad *front, int count, int w, int h, bool hidden, GLenum filter) {
        Sweep reverse;
        reverse.record(1, view, front, count, &tiles, w, h);
        reverse.record(0, view, &back, 1, nullptr, bw, bh);
        const Cut *cut = reverse.take(0);
        if (!cut) {
            std::fprintf(stderr, "Missing cut for %d x %d, %d sparse instances, %d opaque spans; largest [%d,%d)..[%d,%d)\n",
                w, h, count, tiles.count, tiles.spans[0].x0, tiles.spans[0].y0, tiles.spans[0].x1, tiles.spans[0].y1);
        }
        assert(cut && cut->hidden() == hidden);
        auto paint = [&](const Quad &q, int id) {
            glBindTexture(GL_TEXTURE_2D, tex[id]);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
            glVertexAttrib4fv(8, q.world);
            glVertexAttrib4f(9, q.world[4], q.world[5], 1.f/(id?w:bw), 1.f/(id?h:bh));
            glVertexAttrib4fv(10, q.modulation);
            glVertexAttrib4fv(11, q.msdf);
            glVertexAttrib4fv(12, q.dst_rect);
            glVertexAttrib4fv(13, q.src_rect);
            glDrawArrays(GL_TRIANGLE_FAN, 0, 4);
        };
        auto draw = [&](bool cull, bool window) {
            glUniform1ui(glGetUniformLocation(program, "batch_flags"), window ? Sts2DirectWindow::BATCH_FLAG : 0);
            glClear(GL_COLOR_BUFFER_BIT);
            if (cull) {
                int area = 0;
                glEnable(GL_SCISSOR_TEST);
                cut->draw([&](int x, int y, int width, int height) {
                    area += width * height;
                    glScissor(x, Sts2DirectWindow::scissor_y(window ? H : 0, y, height), width, height);
                    paint(back, 0);
                });
                glDisable(GL_SCISSOR_TEST);
                assert(area == W * H - cut->hole.area());
            } else paint(back, 0);
            for (int i = 0; i < count; ++i) paint(front[i], 1);
            Image pixels(W * H);
            glReadPixels(0, 0, W, H, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
            assert(glGetError() == GL_NO_ERROR);
            return pixels;
        };
        for (bool window : {false, true}) {
            const auto expected = draw(false, window);
            assert(expected[W/3] != expected[W*H/2 + W/4]);
            assert(draw(true, window) == expected);
        }
        return cut->hole.area();
    };
    constexpr int w = 2048, h = 960;
    Image rgba(w*h);
    for (int i = 0; i < w*h; ++i) rgba[i] = {uint8_t(i/w), uint8_t(i), 128, 255};
    auto upload = [&]() {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        return measure(rgba.front().data(), w*h*4, w, h, 1);
    };
    Quad front[64];
    compare(upload(), front, 1, w, h, true, GL_LINEAR);
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        if (x < 257 || x >= 1321 || y < 93 || y >= 629) rgba[y*w+x][3] = uint8_t((x+y)%254);
    }
    const Tiles partial = upload();
    front[0].world[0] = .875f;
    front[0].world[4] = 34.487f;
    front[0].world[5] = -7.51f;
    front[0].src_rect[0] = .0625f;
    front[0].src_rect[1] = .125f;
    for (GLenum f : {GL_LINEAR, GL_NEAREST}) for (int flip = 0; flip < 4; ++flip) {
        front[0].src_rect[2] = flip & 1 ? -.875f : .875f;
        front[0].src_rect[3] = flip & 2 ? -.75f : .75f;
        assert(compare(partial, front, 1, w, h, false, f) > W * H / 5);
    }
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        rgba[y*w+x][3] = y < (x < w/2 ? h/4 : 3*h/4) ? 255 : 0;
    }
    front[0] = {};
    auto sparse = Sts2Alpha::measure(rgba.front().data(), w*h*4, w, h);
    int n = sparse.expand(front, 64, true);
    assert(n > 1);
    assert(compare(upload(), front, n, w, h, false, GL_LINEAR) > W * H / 4);

    // Optional real, local re-export. Do not require or redistribute game data.
    bool astc = std::strstr(reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS)), "GL_KHR_texture_compression_astc_ldr");
    for (int i = 2; i < argc; ++i) {
        std::ifstream source(argv[i], std::ios::binary);
        assert(source);
        std::vector<uint8_t> file(std::istreambuf_iterator<char>(source), {});
        assert(file.size() > 52 && !std::memcmp(file.data(), "GST2", 4) && file[48] == 35);
        int tw = file[40] | (file[41] << 8), th = file[42] | (file[43] << 8);
        int bytes = int(file.size()) - 52;
        assert(bytes == ((tw+3)/4) * ((th+3)/4) * 16);
        const auto *data = file.data() + 52;
        const auto tiles = measure(data, bytes, tw, th, 4);
        assert(tiles.count);
        if (!astc) {
            std::printf("No ASTC sampling; %d upload spans for %s\n", tiles.count, argv[i]);
            continue;
        }
        glCompressedTexImage2D(GL_TEXTURE_2D, 0, 0x93b0, tw, th, 0, bytes, data);
        front[0] = {};
        const auto shape = Sts2Alpha::measure_astc(data, bytes, tw, th, 4);
        n = shape.expand(front, 64, true);
        if (!n) {
            const float texel[2] = {1.f / tw, 1.f / th};
            shape.clip(front[0].src_rect, front[0].dst_rect, texel);
            n = 1;
        }
        const int removed = compare(tiles, front, n, tw, th, false, GL_LINEAR);
        std::printf("PASS: real ASTC layer %s: %d spans, %d original instances, %d background pixels removed\n", argv[i], tiles.count, n, removed);
    }
    glDeleteBuffers(1, &ubo);
    glDeleteTextures(2, tex);
    glDeleteVertexArrays(1, &vao);
    glDeleteProgram(program);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc >= 2);
    reject_unsafe();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLConfig config;
    EGLint count;
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint pb[] = {EGL_WIDTH, W, EGL_HEIGHT, H, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pb);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    exercise(argc, argv);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    puts("PASS: opaque tile upload, reverse coverage, barriers, sparse bands, full skip and scissor GLES pixels.");
}
