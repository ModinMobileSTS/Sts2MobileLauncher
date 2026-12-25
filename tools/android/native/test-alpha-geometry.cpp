// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. Compare the actual Android
// bounds/quad remap against untrimmed, instanced GLES draws, including overdraw
// into a transparent target. The coverage pass counts rasterized screen pixels.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_alpha_geometry.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstddef>
#include <cstdio>
#include <vector>

namespace {
constexpr int width = 1024, height = 512, side = 256;
using Pixel = std::array<uint8_t, 4>;
using Image = std::vector<Pixel>;
struct Quad {
    float src[4];
    float dst[4];
};
using Batch = std::array<Quad, 4>;

GLuint shader(GLenum type, const char *source) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &source, nullptr);
    glCompileShader(id);
    GLint ok;
    glGetShaderiv(id, GL_COMPILE_STATUS, &ok);
    assert(ok);
    return id;
}

void exercise() {
    const GLuint vs = shader(GL_VERTEX_SHADER, R"(#version 300 es
        layout(location=0) in vec4 src;
        layout(location=1) in vec4 dst;
        out vec2 uv;
        flat out vec4 region;
        void main() {
            int x = gl_VertexID >> 1;
            vec2 corner = vec2(x, (gl_VertexID ^ x) & 1);
            uv = src.xy + abs(src.zw) * corner;
            region = vec4(src.xy, src.xy + abs(src.zw));
            vec2 pos = dst.xy + dst.zw * mix(corner, 1.0 - corner, lessThan(src.zw, vec2(0.0)));
            gl_Position = vec4(pos / vec2(512., 256.) - 1., 0., 1.);
        }
    )");
    const GLuint fs = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
        precision highp float;
        in vec2 uv;
        flat in vec4 region;
        uniform highp sampler2D page;
        uniform vec2 half_texel;
        uniform bool coverage;
        out vec4 result;
        void main() {
            vec2 sample_uv = clamp(uv, region.xy + half_texel, region.zw - half_texel);
            result = coverage ? vec4(1.) : texture(page, sample_uv);
        }
    )");
    const GLuint program = glCreateProgram();
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    GLint linked;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    assert(linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    glUseProgram(program);
    glViewport(0, 0, width, height);
    glDisable(GL_DITHER);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    GLuint texture, instances;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glGenBuffers(1, &instances);
    glBindBuffer(GL_ARRAY_BUFFER, instances);
    glVertexAttribPointer(0, 4, GL_FLOAT, GL_FALSE, sizeof(Quad), nullptr);
    glVertexAttribPointer(1, 4, GL_FLOAT, GL_FALSE, sizeof(Quad), reinterpret_cast<void *>(offsetof(Quad, dst)));
    for (GLuint i : {0u, 1u}) {
        glEnableVertexAttribArray(i);
        glVertexAttribDivisor(i, 1);
    }
    const GLint coverage = glGetUniformLocation(program, "coverage");
    const GLint half_texel = glGetUniformLocation(program, "half_texel");
    Image reference(width * height), output(width * height);
    auto draw = [&](const Batch &batch, bool mask, Image &pixels) {
        glClear(GL_COLOR_BUFFER_BIT);
        glUniform1i(coverage, mask);
        glBufferData(GL_ARRAY_BUFFER, sizeof(batch), batch.data(), GL_STREAM_DRAW);
        glDrawArraysInstanced(GL_TRIANGLE_FAN, 0, 4, batch.size());
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    };
    auto area = [&](const Batch &batch) {
        draw(batch, true, output);
        return std::count_if(output.begin(), output.end(), [](const Pixel &p) { return p[3] != 0; });
    };

    // Nonzero RGB under clear pixels, a single alpha=1 outlier, and strong
    // color variation across y=160, the flipped atlas region's bottom edge.
    Image page(side * side, {97, 61, 233, 0});
    for (int y = 90; y < 169; ++y) {
        for (int x = 82; x < 144; ++x) {
            page[y * side + x] = {uint8_t(x), uint8_t(y), uint8_t(y < 160 ? 0 : 255), uint8_t(x % 2 ? 128 : 255)};
        }
    }
    page[76 * side + 75] = {255, 255, 255, 1};
    auto upload = [&]() {
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, side, side, 0, GL_RGBA, GL_UNSIGNED_BYTE, page.data());
        return Sts2Alpha::measure(reinterpret_cast<const uint8_t *>(page.data()), page.size() * sizeof(Pixel), side, side);
    };
    const auto bounds = upload();
    const Batch full = {{
        {{0, 0, 1, 1}, {0, 0, 512, 512}},
        {{0.25f, 0.125f, -0.5f, -0.5f}, {512, 0, 512, 512}},
        {{0, 0, -1, 1}, {128, 64, 256, 256}},
        {{0, 0, 0.125f, 0.125f}, {128, 64, 256, 256}},
    }};
    for (const GLenum filter : {GL_NEAREST, GL_LINEAR}) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
        for (const float logical_size : {256.f, 512.f}) {
            const float texel[] = {1 / logical_size, 1 / logical_size};
            glUniform2f(half_texel, texel[0] / 2, texel[1] / 2);
            Batch trimmed = full;
            for (auto &q : trimmed) {
                bounds.clip(q.src, q.dst, texel);
            }
            draw(full, false, reference);
            draw(trimmed, false, output);
            assert(reference == output);
            if (filter == GL_NEAREST) {
                assert(output[152 * width + 150][3] == 1);
            }
            assert(output[210 * width + 220][3] > 0 && output[100 * width + 768][3] > 0);
            const auto before = area(full), after = area(trimmed);
            assert(before == width * height && after > 0 && after * 3 < before);
        }
    }

    // A region extending outside the page can sample clamped edges; never
    // intersect it as though it were an ordinary atlas slice.
    const float texel[] = {1.f / side, 1.f / side};
    Quad outside = {{-0.5f, 0, 1, 1}, {0, 0, 512, 512}};
    bounds.clip(outside.src, outside.dst, texel);
    assert(outside.src[0] == -0.5f && outside.src[2] == 1 && outside.dst[2] == 512);
    std::fill(page.begin(), page.end(), Pixel{255, 0, 255, 0});
    const auto clear = upload();
    Batch empty = full;
    for (auto &q : empty) {
        clear.clip(q.src, q.dst, texel);
    }
    assert(area(empty) == 0);
    std::fill(page.begin(), page.end(), Pixel{0, 255, 0, 255});
    const auto opaque = upload();
    Batch solid = full;
    for (auto &q : solid) {
        opaque.clip(q.src, q.dst, texel);
    }
    draw(solid, false, output);
    assert(std::all_of(output.begin(), output.end(), [](const Pixel &p) { return p[1] == 255 && p[3] == 255; }));
    // LDR ASTC void-extent blocks. Nonzero RGB under a clear alpha is legal.
    // A non-constant, HDR or bounded-extent block must never be inferred clear.
    using Block = std::array<uint8_t, 16>;
    const Block transparent = {0xfc, 0xfd, 255, 255, 255, 255, 255, 255, 0, 0, 255, 255, 0, 0, 0, 0};
    bool hardware_astc = false;
    GLint n = 0;
    glGetIntegerv(GL_NUM_EXTENSIONS, &n);
    for (GLint i = 0; i < n; ++i) {
        const char *ext = reinterpret_cast<const char *>(glGetStringi(GL_EXTENSIONS, i));
        hardware_astc |= std::strcmp(ext, "GL_KHR_texture_compression_astc_ldr") == 0;
    }
    for (int block : {4, 8}) {
        int cells = side / block;
        std::vector<Block> encoded(cells * cells, transparent);
        auto scan = [&] {
            return Sts2Alpha::measure_astc(encoded.front().data(), encoded.size() * 16, side, side, block);
        };
        assert(scan().active() && scan().right == 0);
        assert(!Sts2Alpha::measure_astc(encoded.front().data(), encoded.size() * 16 - 1, side, side, block).active());
        for (int byte : {0, 1, 3, 14, 15}) {
            encoded.back()[byte] ^= byte == 1 ? 2 : 1;
            const auto edge = scan();
            assert(edge.active() && edge.bottom == 1 && edge.right == 1 && edge.left > 0.9);
            encoded.back() = transparent;
        }
        const auto partial = Sts2Alpha::measure_astc(encoded.front().data(), encoded.size() * 16, side - 1, side + 2, block);
        assert(!partial.active()); // requires a further row, not a rounded-down image
        encoded.resize(cells * (cells + 1), transparent);
        encoded.back()[14] = 1;
        const auto tail = Sts2Alpha::measure_astc(encoded.front().data(), encoded.size() * 16, side - 1, side + 2, block);
        assert(tail.active() && tail.top > 0.98 && tail.bottom == 1 && tail.right == 1);
        encoded.resize(cells * cells);
        std::fill(page.begin(), page.end(), Pixel{0, 255, 0, 0});
        for (int y = 64; y < 160; ++y) {
            for (int x = 80; x < 144; ++x) {
                Block &b = encoded[y / block * cells + x / block];
                b[14] = b[15] = 128;
                page[y * side + x][3] = 128;
            }
        }
        const auto compressed = scan();
        assert(compressed.active() && compressed.left == 78.f / side && compressed.bottom == 162.f / side);
        if (hardware_astc) {
            const GLenum format = block == 4 ? 0x93b0 : 0x93b7; // GL_COMPRESSED_RGBA_ASTC_{4x4,8x8}_KHR
            glCompressedTexImage2D(GL_TEXTURE_2D, 0, format, side, side, 0, encoded.size() * 16, encoded.data());
        } else {
            upload(); // Compare the same coverage against decoded texels on GLES without ASTC.
        }
        glUniform2f(half_texel, texel[0] / 2, texel[1] / 2);
        Batch cut = full;
        for (auto &q : cut) compressed.clip(q.src, q.dst, texel);
        draw(full, false, reference);
        draw(cut, false, output);
        assert(reference == output && output[210 * width + 220][1] > 0);
        assert(area(cut) * 3 < area(full));
    }
    std::printf("PASS: ASTC 4x4 and 8x8 transparent block bounds (%s).\n", hardware_astc ? "native ASTC sampling" : "decoded test texels");
    glDeleteBuffers(1, &instances);
    glDeleteTextures(1, &texture);
    glDeleteProgram(program);
}
} // namespace

int main() {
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
    exercise();
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    puts("PASS: GLES alpha geometry, instanced scaled and flipped atlas pixels, transparent margins and raster coverage.");
}
