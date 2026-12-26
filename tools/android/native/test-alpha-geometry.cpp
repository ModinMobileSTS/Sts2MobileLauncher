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
#include <fstream>
#include <string>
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
    if (!ok) {
        char log[2048];
        glGetShaderInfoLog(id, sizeof(log), nullptr, log);
        std::fprintf(stderr, "%s\n", log);
    }
    assert(ok);
    return id;
}

// Run both stock canvas stages in addition to the coverage-only fixture.
// Use the real per-instance lanes for UVs, modulation and strip endpoints.
GLuint canvas(const std::string &root, const char *definitions = "", bool clip = false) {
    GLuint id = glCreateProgram();
    std::ifstream input(root + "/canvas.glsl");
    assert(input);
    std::string prefix = "#version 300 es\nprecision highp float;\nprecision highp int;\n"
                         "#define DISABLE_LIGHTING\n#define MAX_GLOBAL_SHADER_UNIFORMS 256\n";
    prefix += definitions;
    std::string line, code;
    auto attach = [&](GLenum stage) {
        GLuint obj = shader(stage, code.c_str());
        glAttachShader(id, obj);
        glDeleteShader(obj);
    };
    while (std::getline(input, line)) {
        if (line == "#[vertex]") { code = prefix; continue; }
        if (line == "#[fragment]") { attach(GL_VERTEX_SHADER); code = prefix; continue; }
        if (clip && line == "#CODE : FRAGMENT") {
            code += "color.rgb = texelFetch(color_buffer, ivec2(gl_FragCoord.xy), 0).rgb;\n";
        }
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
    return id;
}

// Compare the stock CLIP_ONLY operation (a screen copy, two fills and a mask)
// with the one-pass shader. The two fills are offset, partially transparent
// and change width independently during a hit. No game textures are needed.
void exercise_clips(const std::string &shaders) {
    const GLuint plain = canvas(shaders, "#define USE_NINEPATCH\n");
    const GLuint clip = canvas(shaders, "#define USE_NINEPATCH\n", true);
    const GLuint combined = canvas(shaders, "#define USE_NINEPATCH\n#define STS2_BAR\n");
    constexpr int w = 160, h = 40;
    GLuint fbo[2], tex[4], buf, vao;
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glGenFramebuffers(2, fbo);
    glGenTextures(4, tex);
    for (int i = 0; i < 4; ++i) {
        glBindTexture(GL_TEXTURE_2D, tex[i]);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        if (i < 2) {
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGB10_A2, w, h);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo[i]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex[i], 0);
            assert(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE);
        } else {
            const int tw = i == 2 ? 15 : 12, th = i == 2 ? 16 : 10;
            Image img;
            for (int y = 0; y < th; ++y) for (int x = 0; x < tw; ++x) {
                int edge = std::min({x, tw-1-x, y, th-1-y});
                img.push_back({255, uint8_t(162 + y * 5), 209, uint8_t(std::min(255, 127 * edge))});
            }
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, tw, th, 0, GL_RGBA, GL_UNSIGNED_BYTE, img.data());
        }
    }
    glGenBuffers(1, &buf);
    float ubo[1024] = {};
    ubo[0] = ubo[5] = ubo[10] = ubo[15] = ubo[26] = ubo[31] = 1;
    ubo[16] = 2.f / w;
    ubo[21] = 2.f / h;
    ubo[28] = ubo[29] = -1;
    std::fill_n(ubo + 48, 4, 1.f);
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, buf);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(ubo), ubo, GL_STATIC_DRAW);
    glViewport(0, 0, w, h);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
    glVertexAttrib4f(8, 1, 0, 0, 1);
    glVertexAttrib4f(13, 0, 0, 1, 1);
    glVertexAttribI4ui(14, 0, 0, 1 << 8, 0);
    using V = std::array<float,4>;
    const V margins{6, 0, 6, 0}, mask{12, 14, 130, 10};
    auto rect = [&](GLuint program, int image, V box, V color) {
        glUseProgram(program);
        glBindTexture(GL_TEXTURE_2D, tex[image]);
        glVertexAttrib4f(9, 0, 0, image == 2 ? 1.f/15 : 1.f/12, image == 2 ? 1.f/16 : 1.f/10);
        glVertexAttrib4fv(10, color.data());
        glVertexAttrib4fv(11, margins.data());
        glVertexAttrib4fv(12, box.data());
        glDrawArrays(GL_TRIANGLE_FAN, 0, 4);
    };
    glUseProgram(clip);
    glUniform1i(glGetUniformLocation(clip, "color_buffer"), 1);
    glUseProgram(combined);
    glUniform1i(glGetUniformLocation(combined, "normal_texture"), 1);
    auto input = [&](const char *name, V v) { glUniform4fv(glGetUniformLocation(combined, name), 1, v.data()); };
    for (float amount : {0.125f, 1.f}) for (float current : {12.f, 35.25f, 92.f, 130.f}) {
        const V back{13, 10, 89.f, 18}, front{12, 10, current, 18};
        const V orange{1, .5f, 0, amount}, shield{.25f, .45f, .7f, amount};
        auto render = [&](bool fused) {
            glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
            glClearColor(.1f, .14f, .08f, 1.f);
            glClear(GL_COLOR_BUFFER_BIT);
            glActiveTexture(GL_TEXTURE1);
            glBindTexture(GL_TEXTURE_2D, tex[fused ? 2 : 1]);
            glActiveTexture(GL_TEXTURE0);
            if (!fused) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[1]);
                glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                rect(plain, 2, back, orange);
                rect(plain, 2, front, shield);
                glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
            } else {
                glUseProgram(combined);
                input("bar_back", {1, -4, back[2], back[3]});
                input("bar_front", {0, -4, front[2], front[3]});
                input("bar_back_color", orange);
                input("bar_front_color", shield);
                input("bar_margins", margins);
            }
            rect(fused ? combined : clip, 3, mask, {1, 1, 1, amount});
            Image pixels(w*h);
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
            assert(glGetError() == GL_NO_ERROR);
            return pixels;
        };
        const auto reference = render(false), result = render(true);
        if (amount == 1 && current == 35.25f) {
            assert(reference[18*w+30][2] > 100 && reference[18*w+75][0] > 200);
            assert(reference[18*w+115] == reference[0] && reference[14*w+30] == reference[0]);
        }
        // The original has two extra intermediate RGB10_A2 stores.
        for (size_t i = 0; i < result.size(); ++i) for (int j = 0; j < 4; ++j)
            assert(std::abs(int(reference[i][j]) - int(result[i][j])) <= 1);
    }
    // A single tinted icon anchored independently from the mask. The mask
    // never paints the icon outside its own bounds, even with a bigger icon.
    const GLuint image = canvas(shaders), mask_program = canvas(shaders, "", true);
    const GLuint icon = canvas(shaders, "#define STS2_ICON_MASK\n");
    glUseProgram(mask_program);
    glUniform1i(glGetUniformLocation(mask_program, "color_buffer"), 1);
    glUseProgram(icon);
    glUniform1i(glGetUniformLocation(icon, "normal_texture"), 1);
    const V frame{26, 7, 24, 25};
    for (V box : {V{24.25f, 9.75f, 24.24f, 25.25f}, V{16, 1, 48, 38}, V{34, 12, 12, 9}}) {
        for (V tint : {V{1, .4f, .8f, 1}, V{.9f, 1.1f, .25f, .5f}}) {
            auto render = [&](bool fused) {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
                glClear(GL_COLOR_BUFFER_BIT);
                glActiveTexture(GL_TEXTURE1);
                glBindTexture(GL_TEXTURE_2D, tex[fused ? 3 : 1]);
                glActiveTexture(GL_TEXTURE0);
                if (!fused) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo[1]);
                    glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
                    rect(image, 2, box, tint);
                    glBindFramebuffer(GL_FRAMEBUFFER, fbo[0]);
                    rect(mask_program, 3, frame, {1, 1, 1, 1});
                } else {
                    glUseProgram(icon);
                    glUniform4f(glGetUniformLocation(icon, "icon_mask_uv"), (box[0]-frame[0])/frame[2],
                        (box[1]-frame[1])/frame[3], box[2]/frame[2], box[3]/frame[3]);
                    rect(icon, 2, box, tint);
                }
                Image pixels(w*h);
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
                assert(glGetError() == GL_NO_ERROR);
                return pixels;
            };
            const auto reference = render(false), result = render(true);
            assert(reference[16*w+39] != reference[0] && result[16*w+20] == reference[0]);
            for (size_t i = 0; i < result.size(); ++i) for (int j = 0; j < 4; ++j)
                assert(std::abs(int(reference[i][j]) - int(result[i][j])) <= 1);
        }
    }
    for (auto id : {image, mask_program, icon}) glDeleteProgram(id);
    std::puts("PASS: single-icon mask vs CLIP_ONLY, independent scale, tint, offset and overhang.");
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(2, fbo);
    glDeleteVertexArrays(1, &vao);
    glDeleteBuffers(1, &buf);
    glDeleteTextures(4, tex);
    for (auto id : {plain, clip, combined}) glDeleteProgram(id);
    std::puts("PASS: direct bar vs RGB10_A2 mask, layered damage, tint, alpha fade and transparent edges.");
}

void exercise_bands(const std::string &shaders, int w, int h, int reduced_art_pixels = 0) {
    Image image(w * h, {222, 33, 17, 0});
    // Two separated contours and a partly transparent cross-column seam.
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            if (y < 3 * h / 64 + x / 8 || y >= 25 * h / 32 + x / 16 || (x >= 60 && x < 64)) {
                image[y * w + x] = {32, uint8_t(y / 8), 232, 128};
            }
        }
    }
    const auto *rgba = reinterpret_cast<const uint8_t *>(image.data());
    const auto bytes = image.size() * 4;
    if (reduced_art_pixels) {
        // Same uploaded level without the importer hint is an ordinary small texture.
        assert(Sts2Alpha::measure(rgba, bytes, w, h).bands.empty());
        assert(Sts2Alpha::measure(rgba, bytes - 1, w, h, reduced_art_pixels).bands.empty());
    }
    auto shape = Sts2Alpha::measure(rgba, bytes, w, h, reduced_art_pixels);
    assert(!shape.Bounds::active() && shape.active());
    struct Row {
        float msdf[4] = {}, dst_rect[4] = {0, 0, width, height}, src_rect[4] = {0, 0, 1, 1};
    };
    Row rows[65];
    const uint32_t capacity = shape.bands.size();
    assert(capacity > 1 && capacity <= 64);
    assert(shape.expand(rows, capacity - 1, true) == 0 && rows[0].msdf[3] == 0);
    rows[0].src_rect[2] = .5;
    assert(shape.expand(rows, capacity, true) == 0); // atlas region
    rows[0].src_rect[2] = 1;
    float covered = 0;
    for (const auto &b : shape.bands) covered += (b.right - b.left) * (b.bottom - b.top);
    assert(covered < .48f);
    GLuint original = canvas(shaders), simple = canvas(shaders, "#define STS2_PLAIN_RECT\n");
    GLuint buf[2], tex;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, image.data());
    glGenBuffers(2, buf);
    float ubo[1024] = {};
    ubo[0] = ubo[5] = ubo[10] = ubo[15] = ubo[26] = ubo[31] = 1;
    ubo[16] = 2.f / width;
    ubo[21] = 2.f / height;
    ubo[28] = ubo[29] = -1;
    ubo[48] = ubo[49] = 1;
    ubo[50] = .75f;
    ubo[51] = .875f;
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, buf[0]);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(ubo), ubo, GL_STATIC_DRAW);
    glBindBuffer(GL_ARRAY_BUFFER, buf[1]);
    glDisableVertexAttribArray(0);
    glDisableVertexAttribArray(1);
    glVertexAttrib4f(8, 1, 0, 0, 1);
    glVertexAttrib4f(9, 0, 0, 1.f / w, 1.f / h);
    glVertexAttrib4f(10, 1, .5f, .75f, .75f);
    for (int i = 0; i < 3; ++i) {
        glEnableVertexAttribArray(11 + i);
        glVertexAttribPointer(11 + i, 4, GL_FLOAT, GL_FALSE, sizeof(Row), reinterpret_cast<void *>(16 * i));
        glVertexAttribDivisor(11 + i, 1);
    }
    auto draw = [&](GLuint program, int n) {
        glUseProgram(program);
        glClear(GL_COLOR_BUFFER_BIT);
        glBufferData(GL_ARRAY_BUFFER, n * sizeof(Row), rows, GL_STREAM_DRAW);
        glDrawArraysInstanced(GL_TRIANGLE_FAN, 0, 4, n);
        Image pixels(width * height);
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        assert(glGetError() == GL_NO_ERROR);
        return pixels;
    };
    for (GLenum filter : {GL_LINEAR, GL_NEAREST}) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
        for (int flip = 0; flip < 4; ++flip) {
            rows[0] = {};
            if (flip & 1) rows[0].src_rect[2] = -1;
            if (flip & 2) rows[0].src_rect[3] = -1;
            glVertexAttribI4ui(14, 0, 0, 0, 0);
            const Image expected = draw(original, 1);
            assert(expected[width / 2][3] > 0 && expected[width * height / 2 + width / 2][3] == 0);
            assert(draw(simple, 1) == expected);
            // 2:1 minification puts the samples exactly on nearest-neighbour
            // ties. The uncut draw must survive even when the bands fit.
            uint32_t count = shape.expand(rows, capacity, filter == GL_LINEAR);
            assert(count == (filter == GL_LINEAR ? capacity : 0) && rows[capacity].msdf[3] == 0);
            if (!count) {
                const float texel[] = {1.f / w, 1.f / h};
                shape.clip(rows[0].src_rect, rows[0].dst_rect, texel);
                count = 1;
            }
            assert(draw(simple, count) == expected);
            glVertexAttribI4ui(14, 0, 0, 1 << 4, 0); // UV clamp; mixed batches keep the regular shader.
            assert(draw(original, count) == expected);
        }
    }
    std::printf("PASS: actual canvas, %u bands, %.1f%% retained area, stock/fast pixels and flips.\n", capacity, 100 * covered);
    for (int side_px : {4, 8}) {
        using Block = std::array<uint8_t, 16>;
        const Block clear = {252, 253, 255, 255, 255, 255, 255, 255};
        const int cols = w / side_px;
        std::vector<Block> data(cols * (h / side_px), clear);
        for (int x = 0; x < cols; ++x) {
            data[x][14] = 1; // nonzero low alpha byte
            data[data.size() - 1 - x][1] = 255; // uncertain encoding, not empty
        }
        data[cols * (h / side_px / 2) + cols / 2][0] = 0;
        shape = Sts2Alpha::measure_astc(data.front().data(), data.size() * 16, w, h, side_px, reduced_art_pixels);
        auto kept = [&](float x, float y) {
            return std::any_of(shape.bands.begin(), shape.bands.end(), [&](const auto &b) {
                return b.left <= x && b.right >= x && b.top <= y && b.bottom >= y;
            });
        };
        assert(kept(0, 0) && kept(1, 1) && kept(.5f - 1.f / w, .5f) && !kept(.2f, .5f));
        shape = {};
        assert(!shape.active() && !shape.expand(rows, 64, true));
    }
    glUseProgram(0);
    glDeleteProgram(simple);
    glDeleteProgram(original);
    glDeleteTextures(1, &tex);
    glDeleteBuffers(2, buf);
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

int main(int argc, char **argv) {
    assert(argc == 2);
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
    exercise_bands(argv[1], 2048, 1024);
    exercise_bands(argv[1], 1024, 480, 2048 * 960);
    exercise_clips(argv[1]);
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    puts("PASS: GLES alpha geometry, instanced scaled and flipped atlas pixels, transparent margins and raster coverage.");
}
