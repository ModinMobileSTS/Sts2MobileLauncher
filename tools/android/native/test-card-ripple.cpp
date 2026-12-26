// c++ -std=c++17 -O2 -I"$G/drivers/gles3/storage" test-card-ripple.cpp -lEGL -lGLESv2
// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./a.out "$G/drivers/gles3/shaders" "$V115_PROJECT"
// Read the original shader and raw, non-mipmapped GST2 from the unpacked game.
#include "sts2_card_ripple.h"
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {
using Sts2CardRipple::Draw;
constexpr int w = 416, h = 402;
float params[] = {.005f, .02f, 0.f, .03f};
float tint[] = {0.f, .957f, .988f, .98f};

Draw prepare(size_t bytes = sizeof(params)) {
    return Sts2CardRipple::prepare(reinterpret_cast<const uint8_t *>(params), bytes, tint);
}

void fallback() {
    assert(prepare(12) == Draw::ORIGINAL && prepare(20) == Draw::ORIGINAL);
    for (int i : {0, 1, 3}) {
        float old = params[i];
        params[i] = std::nextafter(old, 1.f);
        assert(prepare() == Draw::ORIGINAL);
        params[i] = old;
    }
    for (float width : {-0.f, -1.f, 0x1p-26f, std::nextafter(.15f, 1.f), NAN}) {
        params[2] = width;
        assert(prepare() == Draw::ORIGINAL);
    }
    params[2] = 0;
    for (float alpha : {-1.f, std::nextafter(.98f, 1.f), 1.f, NAN}) {
        tint[3] = alpha;
        assert(prepare() == Draw::ORIGINAL);
    }
    tint[3] = .98f;
    assert(prepare() == Draw::SKIP);
    params[2] = .15f;
    assert(prepare() == Draw::CROP);
    Sts2CardRipple::Scissor box;
    assert(!Sts2CardRipple::scissor(NAN, 0, 512, 0, 0, 512, box));
    assert(!Sts2CardRipple::scissor(0, 0, 512, 0, 0, INFINITY, box));
}

std::string load(const std::string &path) {
    std::ifstream input(path, std::ios::binary);
    assert(input);
    return {std::istreambuf_iterator<char>(input), {}};
}

void upload(const std::string &project) {
    auto meta = load(project + "/images/packed/card_template/card_frame_sdf.exr.import");
    const std::string key = "path=\"res://";
    auto start = meta.find(key) + key.size();
    auto data = load(project + "/" + meta.substr(start, meta.find('"', start) - start));
    assert(data.size() == 52 + 512 * 512 * 8 && data.compare(0, 4, "GST2") == 0 && data[48] == 15);
    const char *rgba = data.data() + 52;
    int support = 0;
    assert(prepare() == Draw::CROP);
    for (int i = 0; i < 512 * 512; ++i) {
        uint16_t a;
        std::memcpy(&a, rgba + 8 * i + 6, sizeof(a));
        assert(a <= 0x3c00); // non-negative, finite and <= 1 in half precision
        if (a < 0x3a67) continue; // first half at or above .8
        ++support;
        int x = i % 512, y = i / 512;
        assert(x - 2 >= 256 - Sts2CardRipple::half_width && y - 2 >= 256 - Sts2CardRipple::half_height);
        assert(x + 3 <= 256 + Sts2CardRipple::half_width && y + 3 <= 256 + Sts2CardRipple::half_height);
    }
    assert(support > 100000);
    GLuint tex;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, 512, 512, 0, GL_RGBA, GL_HALF_FLOAT, rgba);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
}

// Inject the local material into the patched GLES canvas template, retaining
// its quad corners, varying interpolation, texture lookup and live std140 UBO.
GLuint program(const std::string &root, const std::string &project) {
    std::ifstream source(project + "/shaders/card_ripple.gdshader");
    std::string line, uniforms, body;
    while (std::getline(source, line)) {
        if (line.find("uniform ") == 0) uniforms += line.substr(8) + '\n';
        if (line.find("void fragment()") == 0) body = line.substr(line.find('{'));
        else if (!body.empty()) body += line + '\n';
    }
    body.insert(body.find("smoothstep(0,") + 12, ".0"); // GLSL ES requires a float literal
    const std::string prefix = "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\n"
            "#define DISABLE_LIGHTING\n#define MAX_GLOBAL_SHADER_UNIFORMS 256\n#define MATERIAL_UNIFORMS_USED\n"
            "#define TIME time\n#define COLOR color\n";
    std::ifstream input(root + "/canvas.glsl");
    assert(input);
    GLuint id = glCreateProgram();
    std::string code;
    auto attach = [&](GLenum type) {
        GLuint shader = glCreateShader(type);
        const char *src = code.c_str();
        glShaderSource(shader, 1, &src, nullptr);
        glCompileShader(shader);
        GLint ok;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char log[2048];
            glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
            std::fprintf(stderr, "%s\n", log);
        }
        assert(ok);
        glAttachShader(id, shader);
        glDeleteShader(shader);
    };
    while (std::getline(input, line)) {
        if (line == "#[vertex]") { code = prefix; continue; }
        if (line == "#[fragment]") { attach(GL_VERTEX_SHADER); code = prefix; continue; }
        if (line == "#CODE : FRAGMENT") code += body;
        if (code.empty() || line == "#GLOBALS" || line.find("#CODE :") == 0) continue;
        if (line == "#MATERIAL_UNIFORMS") line = uniforms;
        if (line.find("#include \"") == 0) line = load(root + "/" + line.substr(10, line.size() - 11));
        code += line + '\n';
    }
    attach(GL_FRAGMENT_SHADER);
    glLinkProgram(id);
    GLint linked;
    glGetProgramiv(id, GL_LINK_STATUS, &linked);
    assert(linked);
    glUniformBlockBinding(id, glGetUniformBlockIndex(id, "CanvasData"), 0);
    glUniformBlockBinding(id, glGetUniformBlockIndex(id, "MaterialUniforms"), 4);
    return id;
}

void pixels() {
    GLuint buffers[2];
    glGenBuffers(2, buffers);
    glViewport(0, 0, w, h);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE, GL_ZERO, GL_ONE);
    glClearColor(.1f, .125f, .25f, 1.f);
    glVertexAttrib4f(9, w * .5f, h * .5f, 1.f / 512, 1.f / 512);
    glVertexAttrib4fv(10, tint);
    glVertexAttrib4f(13, 0, 0, 1, 1);
    glVertexAttribI4ui(14, 0, 0, 0, 0);
    float canvas[68] = {};
    canvas[0] = canvas[5] = canvas[10] = canvas[15] = canvas[26] = canvas[31] = 1;
    canvas[16] = 2.f / w;
    canvas[21] = 2.f / h;
    canvas[28] = canvas[29] = -1;
    std::fill_n(canvas + 48, 4, 1.f);
    Sts2CardRipple::Scissor box{};
    glVertexAttrib4f(11, 0, 0, 0, 0);
    auto render = [&](Draw draw) {
        glClear(GL_COLOR_BUFFER_BIT);
        if (draw == Draw::CROP) {
            glEnable(GL_SCISSOR_TEST);
            glScissor(box.x, box.y, box.w, box.h);
        }
        if (draw != Draw::SKIP) glDrawArrays(GL_TRIANGLE_FAN, 0, 4);
        if (draw == Draw::CROP) glDisable(GL_SCISSOR_TEST);
        std::vector<uint8_t> image(w * h * 4);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, image.data());
        assert(glGetError() == GL_NO_ERROR);
        return image;
    };
    const auto clear = render(Draw::SKIP);
    for (bool linear : {false, true}) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, linear ? GL_LINEAR : GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, linear ? GL_LINEAR : GL_NEAREST);
        for (float angle : {0.f, .177f}) {
            float side = angle == 0 ? 384.f : 327.25f;
            assert(Sts2CardRipple::scissor(w * .5f, h * .5f, side * cosf(angle), side * sinf(angle),
                                         -side * sinf(angle), side * cosf(angle), box));
            assert(box.w * box.h < side * side * (angle == 0 ? .48f : .67f));
            glVertexAttrib4f(8, cosf(angle), sinf(angle), -sinf(angle), cosf(angle));
            glVertexAttrib4f(12, -side / 2, -side / 2, side, side);
            for (float t : {0.f, .157f, 15.4f, 3599.9f}) {
                canvas[54] = t;
                glBindBufferBase(GL_UNIFORM_BUFFER, 0, buffers[0]);
                glBufferData(GL_UNIFORM_BUFFER, sizeof(canvas), canvas, GL_DYNAMIC_DRAW);
                for (float width : {0.f, .075f, .15f, .035f, 0.f}) {
                    params[2] = width;
                    glBindBufferBase(GL_UNIFORM_BUFFER, 4, buffers[1]);
                    glBufferData(GL_UNIFORM_BUFFER, sizeof(params), params, GL_DYNAMIC_DRAW);
                    const auto full = render(Draw::ORIGINAL);
                    auto action = prepare();
                    const auto actual = render(action);
                    if (!width) {
                        assert(action == Draw::SKIP && full == clear && actual == full);
                    } else {
                        assert(full != clear && action == Draw::CROP && actual == full);
                    }
                }
            }
        }
    }
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 3);
    fallback();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint surface_attrs[] = {EGL_WIDTH, w, EGL_HEIGHT, h, EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, surface_attrs);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    upload(argv[2]);
    glUseProgram(program(argv[1], argv[2]));
    pixels();
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
}
