// Compile against the patched scene/2d directory; run on surfaceless Mesa.
// Compare the production strip writers and retained streams to fresh, exact
// reference arrays. Render all four streams with UV-dependent color and alpha.
#include "sts2_line_reuse.h"
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <vector>

namespace {
constexpr int width = 160, height = 96;
using Image = std::array<uint8_t, width * height * 4>;
using Color = std::array<float, 4>;
struct Vec {
    float x, y;
    Vec(float x = 0, float y = 0) : x(x), y(y) {}
};
using Points = std::vector<Vec>;
struct Reference {
    Points vertices, uvs;
    std::vector<Color> colors;
    std::vector<int> indices;
    int last[2]{};
};

template<class T> using Stream = Sts2Line::Stream<T, std::vector<T>>;
struct Mesh {
    Stream<Vec> vertices, uvs;
    Stream<Color> colors;
    Stream<int> indices;
    int last[2]{};
    void start(int n, bool gradient, bool texture) {
        vertices.begin(2 * n);
        uvs.begin(texture ? 2 * n : 0);
        colors.begin(gradient ? 2 * n : 1);
        indices.begin(6 * (n - 1));
    }
    void finish() {
        vertices.finish();
        uvs.finish();
        colors.finish();
        indices.finish();
    }
};

template<class T, class S> void compare(const std::vector<T> &want, const S &actual) {
    assert(want.size() == size_t(actual.size()));
    if (!want.empty()) assert(std::memcmp(want.data(), actual.data(), want.size() * sizeof(T)) == 0);
}

GLuint shader(GLenum kind, const char *src) {
    GLuint s = glCreateShader(kind);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    GLint ok;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    assert(ok);
    return s;
}

struct Canvas {
    GLuint program, vao, buffer[4];
    Canvas() {
        program = glCreateProgram();
        GLuint vs = shader(GL_VERTEX_SHADER, R"(#version 300 es
            layout(location=0) in vec2 position;
            layout(location=1) in vec2 uv;
            layout(location=2) in vec4 color;
            out highp vec2 tex;
            out highp vec4 tint;
            void main() {
                vec2 p = mat2(.94,.04,-.02,.92) * position + vec2(3,1);
                gl_Position = vec4(p/vec2(80,48)-1.,0.,1.);
                tex = uv;
                tint = color;
            })");
        GLuint fs = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
            precision highp float;
            in vec2 tex;
            in vec4 tint;
            out vec4 pixel;
            void main() {
                pixel = tint * vec4(.3+.7*fract(tex.x), 1.-.6*tex.y, .8, .75);
            })");
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glDeleteShader(vs);
        glDeleteShader(fs);
        glLinkProgram(program);
        GLint linked;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        assert(linked);
        glUseProgram(program);
        glGenVertexArrays(1, &vao);
        glBindVertexArray(vao);
        glGenBuffers(4, buffer);
        glViewport(0, 0, width, height);
        glEnable(GL_BLEND);
    }
    ~Canvas() {
        glDeleteBuffers(4, buffer);
        glDeleteVertexArrays(1, &vao);
        glDeleteProgram(program);
    }
    template<class S> void upload(int slot, int channels, const S &stream) {
        glBindBuffer(GL_ARRAY_BUFFER, buffer[slot]);
        glBufferData(GL_ARRAY_BUFFER, stream.size() * channels * sizeof(float), stream.data(), GL_STREAM_DRAW);
        glVertexAttribPointer(slot, channels, GL_FLOAT, GL_FALSE, 0, nullptr);
        glEnableVertexAttribArray(slot);
    }
    template<class M> Image render(const M &m, bool additive) {
        glBlendFunc(GL_SRC_ALPHA, additive ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA);
        glClear(GL_COLOR_BUFFER_BIT);
        if (m.indices.size()) {
            upload(0, 2, m.vertices);
            if (m.uvs.size()) upload(1, 2, m.uvs);
            else {
                glDisableVertexAttribArray(1);
                glVertexAttrib2f(1, 0.f, 0.f);
            }
            if (m.colors.size() == 1) {
                glDisableVertexAttribArray(2);
                glVertexAttrib4fv(2, m.colors[0].data());
            } else upload(2, 4, m.colors);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffer[3]);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, m.indices.size() * sizeof(int), m.indices.data(), GL_STREAM_DRAW);
            glDrawElements(GL_TRIANGLES, m.indices.size(), GL_UNSIGNED_INT, nullptr);
        }
        Image pixels;
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        assert(glGetError() == GL_NO_ERROR);
        return pixels;
    }
};

// Pairs, restarting a broken strip, and triangles on alternating sides use
// separate reference appends so that an index, color or UV error is observable.
Image draw(Canvas &canvas, Mesh &out, const Vec *p, int count, int arc, bool gradient = true,
           bool texture = true, bool reuse = true) {
    Reference ref;
    if (reuse) out.start(count, gradient, texture);
    if (!gradient) {
        const Color base{.4f, .1f, .8f, .85f};
        ref.colors.push_back(base);
        out.colors.push_back(base);
    }
    for (int i = 0; i < count; ++i) {
        const float u = float(i) / (count - 1);
        const float half = 3.f + 4.f * u;
        const Vec up{p[i].x, p[i].y - half}, down{p[i].x, p[i].y + half};
        const Color c{1.f-u, .75f, u, .4f+u*.5f};
        const bool connect = i != 0 && i != 9;
        const int j = int(ref.vertices.size());
        ref.vertices.insert(ref.vertices.end(), {up, down});
        if (gradient) ref.colors.insert(ref.colors.end(), {c, c});
        if (texture) ref.uvs.insert(ref.uvs.end(), {Vec(u,0), Vec(u,1)});
        if (connect) {
            ref.indices.insert(ref.indices.end(), {ref.last[0], j+1, ref.last[1], ref.last[0], j, j+1});
            Sts2Line::pair<true>(out, out.last, up, down, c, u, gradient, texture);
        } else {
            Sts2Line::pair<false>(out, out.last, up, down, c, u, gradient, texture);
        }
        ref.last[0] = j;
        ref.last[1] = j+1;
        if (!connect || i+1 == count) continue;
        const int side = i & 1;
        for (int k = 1; k <= arc; ++k) {
            const float a = 1.55f * k / arc;
            Vec v{p[i].x + half * std::sin(a), p[i].y + (side ? -half : half) * std::cos(a)};
            int old = ref.last[1-side];
            int next = int(ref.vertices.size());
            ref.vertices.push_back(v);
            if (gradient) ref.colors.push_back(c);
            if (texture) ref.uvs.emplace_back(u, float(1-side));
            ref.indices.insert(ref.indices.end(), {old, next, ref.last[side]});
            ref.last[1-side] = next;
            Sts2Line::triangle(out, out.last, v, side, gradient, texture);
        }
    }
    if (reuse) out.finish();
    compare(ref.vertices, out.vertices);
    compare(ref.colors, out.colors);
    compare(ref.uvs, out.uvs);
    compare(ref.indices, out.indices);
    auto image = canvas.render(ref, gradient);
    assert(image != Image{} && image == canvas.render(out, gradient));
    return image;
}

void exercise() {
    Canvas canvas;
    Mesh mesh, ordinary;
    Points all;
    for (int i = 0; i < 28; ++i) all.emplace_back(6.f+5.f*i, 44.f + 15.f*std::sin(i*.65f));
    auto original = draw(canvas, ordinary, all.data(), 4, 3, true, true, false);
    assert(draw(canvas, mesh, all.data(), 4, 3) == original);
    auto large = draw(canvas, mesh, all.data(), 28, 7);
    assert(large != original);
    const auto *v = mesh.vertices.data(), *uv = mesh.uvs.data();
    const auto *c = mesh.colors.data();
    const int *index = mesh.indices.data();
    // Same allocation bucket: shrink and re-grow without stale tails.
    assert(draw(canvas, mesh, all.data(), 27, 7) != large);
    assert(draw(canvas, mesh, all.data(), 28, 7) == large);
    assert(mesh.vertices.data() == v && mesh.uvs.data() == uv && mesh.colors.data() == c && mesh.indices.data() == index);
    draw(canvas, mesh, all.data(), 2, 0, false, false);
    draw(canvas, mesh, all.data(), 14, 1, true, false);
    draw(canvas, mesh, all.data(), 5, 4, false, true);
    // A distance-required, coincident trail exits build before any append.
    mesh.start(6, true, true);
    mesh.finish();
    assert(!mesh.vertices.size() && !mesh.uvs.size() && !mesh.colors.size() && !mesh.indices.size());
    assert(canvas.render(mesh, false) == Image{});
    assert(draw(canvas, mesh, all.data(), 4, 3) == original);

    Points physical = all, live = all;
    Sts2Line::Prefix prefix;
    auto compact = [&] { physical.resize(prefix.compact(physical.data(), physical.size())); };
    auto check = [&] {
        const int n = prefix.count(physical.size());
        assert(size_t(n) == live.size());
        const Vec *first = physical.data() + prefix.first;
        assert(std::memcmp(first, live.data(), n * sizeof(Vec)) == 0);
        return draw(canvas, mesh, first, n, 3);
    };
    auto previous = check();
    for (int step = 0; step < 34; ++step) {
        live.erase(live.begin());
        if (prefix.remove_front(physical.size())) compact();
        auto now = check();
        if (!step) assert(previous != now);
        if (step % 3 != 0) {
            Vec tip{140.f - step, 28.f+step};
            live.push_back(tip);
            physical.push_back(tip);
            check();
        }
    }
    // Editing an indexed position in a suffix and returning to normal array
    // operations must not expose expired leading points.
    live[1].x += 9;
    physical[prefix.first+1].x += 9;
    check();
    compact();
    physical.erase(physical.begin()+3);
    live.erase(live.begin()+3);
    check();
}
} // namespace

int main() {
    EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(d, nullptr, nullptr));
    EGLConfig config;
    EGLint n;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(d, attrs, &config, 1, &n) && n == 1);
    const EGLint size[] = {EGL_WIDTH,width,EGL_HEIGHT,height,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(d, config, size);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext ctx = eglCreateContext(d, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(d, surface, surface, ctx));
    exercise();
    eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(d, ctx);
    eglDestroySurface(d, surface);
    eglTerminate(d);
    std::puts("PASS: line stream reuse, joins, shrinking, empty redraws and ordered front removal (GLES pixels)");
}
