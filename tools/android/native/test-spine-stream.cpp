// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1. This exercises the actual
// bounded Android stream, including its VAO, indexed ranges and successive uploads.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_spine_stream.h"
#include <array>
#include <cassert>
#include <cstdio>

namespace {
struct AtlasVertex {
    uint8_t rgba[4];
    float u, v;
};
static_assert(sizeof(AtlasVertex) == 12);
using Attributes = std::array<AtlasVertex, 4>;
using Positions = std::array<float, 8>;
const uint16_t topology[] = {0, 1, 2, 2, 3, 0};
const uint8_t *bytes(const void *data) { return static_cast<const uint8_t *>(data); }

GLuint shader(GLenum type, const char *code) {
    GLuint id = glCreateShader(type);
    glShaderSource(id, 1, &code, nullptr);
    glCompileShader(id);
    GLint status;
    glGetShaderiv(id, GL_COMPILE_STATUS, &status);
    assert(status);
    return id;
}

struct StreamHandles {
    GLuint vao, xy, attributes, indices;
};

StreamHandles exercise() {
    GLuint program = glCreateProgram();
    auto vs = shader(GL_VERTEX_SHADER, R"(#version 300 es
        layout(location=0) in vec2 xy;
        layout(location=3) in vec4 tint;
        layout(location=4) in vec2 uv;
        layout(location=8) in vec2 shift;
        out vec4 rgba;
        out vec2 coords;
        void main() { gl_Position=vec4(xy+shift, 0., 1.); rgba=tint; coords=uv; }
    )");
    auto fs = shader(GL_FRAGMENT_SHADER, R"(#version 300 es
        precision highp float;
        in vec4 rgba;
        in vec2 coords;
        uniform sampler2D page;
        out vec4 pixel;
        void main() { pixel=rgba*texture(page, coords); }
    )");
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glLinkProgram(program);
    GLint linked = 0;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    assert(linked);
    glDeleteShader(vs);
    glDeleteShader(fs);
    glUseProgram(program);
    glViewport(0, 0, 64, 16);
    glEnable(GL_BLEND);
    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
    GLuint page, instance;
    glGenTextures(1, &page);
    glBindTexture(GL_TEXTURE_2D, page);
    const uint8_t texels[] = {255, 0, 0, 255, 0, 255, 0, 255};
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 2, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, texels);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glGenBuffers(1, &instance);
    glBindBuffer(GL_ARRAY_BUFFER, instance);
    float shifts[] = {0, 0, 0.5f, 0};
    glBufferData(GL_ARRAY_BUFFER, sizeof(shifts), shifts, GL_STATIC_DRAW);
    auto pixel = [](int x) {
        std::array<uint8_t, 4> result{};
        glReadPixels(x, 8, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, result.data());
        return result;
    };
    auto clear = []() { glClearColor(0, 0, 0, 0); glClear(GL_COLOR_BUFFER_BIT); };
    auto setup = [&]() {
        glEnableVertexAttribArray(8);
        glVertexAttribDivisor(8, 1);
    };
    auto offset = [&](size_t start) {
        glBindBuffer(GL_ARRAY_BUFFER, instance);
        glVertexAttribPointer(8, 2, GL_FLOAT, GL_FALSE, 8, reinterpret_cast<const void *>(start));
    };
    Sts2Spine::Stream slots;
    const Positions a{-1,-1, 0,-1, 0,1, -1,1}, b{-0.5f,-1, 0.5f,-1, 0.5f,1, -0.5f,1};
    const Positions c{0,-1, 1,-1, 1,1, 0,1};
    auto quad = [&](const Positions &p, float u, uint8_t alpha, const uint16_t *indices = topology) {
        Attributes attributes;
        attributes.fill({{255,255,255,alpha},u,0.5f});
        return slots.append(bytes(p.data()), bytes(attributes.data()), 4, bytes(indices), 6);
    };
    auto render = [&]() {
        slots.upload(setup);
        glBindVertexArray(slots.array);
        offset(0);
        clear();
        slots.draw(0, slots.index_count);
    };
    // Deliberate overlap. Reordering, incorrect index rebasing or mismatched UV
    // and vertex color streams would each produce a different center pixel.
    assert(quad(a, 0.25f, 255) && quad(b, 0.75f, 128));
    render();
    assert(slots.rebased_indices == 12);
    assert(slots.attribute_cache.skipped_bytes == 0 && slots.index_cache.skipped_bytes == 0);
    auto left = pixel(8), overlap = pixel(24), right = pixel(40);
    assert(left[0] == 255 && left[1] == 0 && left[3] == 255);
    assert(overlap[0] == 127 && overlap[1] == 128 && overlap[3] == 255);
    assert(right[0] == 0 && right[1] == 128 && right[3] == 128);
    clear();
    slots.draw(0, 6);
    slots.draw(6, 6);
    assert(pixel(8) == left && pixel(24) == overlap && pixel(40) == right);
    clear();
    offset(8);
    slots.draw(6, 6);
    assert(pixel(24)[3] == 0 && pixel(56) == right);

    // Moving both quads must change the image with only 8 bytes/vertex uploaded.
    slots.reset();
    assert(quad(b, 0.25f, 255) && quad(c, 0.75f, 128));
    render();
    assert(pixel(8)[3] == 0 && pixel(24) == left && pixel(40) == overlap && pixel(56) == right);
    assert(slots.attribute_cache.hits == 1 && slots.attribute_cache.skipped_bytes == 96);
    assert(slots.index_cache.hits == 1 && slots.index_cache.skipped_bytes == 24);
    assert(slots.rebased_indices == 12);
    auto vertex_buffer = [](GLuint location, GLint stride) {
        GLint buffer, actual_stride, size;
        glGetVertexAttribiv(location, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING, &buffer);
        glGetVertexAttribiv(location, GL_VERTEX_ATTRIB_ARRAY_STRIDE, &actual_stride);
        glBindBuffer(GL_ARRAY_BUFFER, GLuint(buffer));
        glGetBufferParameteriv(GL_ARRAY_BUFFER, GL_BUFFER_SIZE, &size);
        assert(actual_stride == stride && size == 8 * stride);
        return GLuint(buffer);
    };
    GLint element_buffer;
    glGetIntegerv(GL_ELEMENT_ARRAY_BUFFER_BINDING, &element_buffer);
    const StreamHandles handles{slots.array, vertex_buffer(0, 8), vertex_buffer(3, 12), GLuint(element_buffer)};
    assert(handles.xy != handles.attributes && vertex_buffer(4, 12) == handles.attributes);
    glBindBuffer(GL_ARRAY_BUFFER, 0);

    // Tint alone changes the second packed range; switching atlas regions with
    // the same tint must also be detected. Neither change needs new indices.
    slots.reset();
    assert(quad(b, 0.25f, 255) && quad(c, 0.75f, 255));
    render();
    assert(pixel(24) == left && pixel(40)[1] == 255 && pixel(56)[3] == 255);
    assert(slots.attribute_cache.skipped_bytes == 96 + 48 && slots.index_cache.hits == 2);
    slots.reset();
    assert(quad(b, 0.25f, 255) && quad(c, 0.25f, 255));
    render();
    assert(pixel(40) == left && pixel(56) == left);
    assert(slots.attribute_cache.skipped_bytes == 96 + 2 * 48 && slots.index_cache.hits == 3);
    assert(slots.rebased_indices == 12);

    // Swapping attachments changes overlap order, not the two local quads.
    slots.reset();
    assert(quad(b, 0.75f, 128) && quad(a, 0.25f, 255));
    render();
    assert(pixel(8) == left && pixel(24) == left && pixel(40) == right);
    assert(slots.index_cache.hits == 4 && slots.rebased_indices == 12);

    // Clipping changes a single index inside the second slot, not its counts.
    const uint16_t clipped[] = {0, 1, 2, 2, 2, 0};
    slots.reset();
    assert(quad(b, 0.75f, 128) && quad(a, 0.25f, 255, clipped));
    render();
    assert(pixel(8)[3] == 0 && pixel(24) == left && pixel(40) == right);
    assert(slots.attribute_cache.hits == 2 && slots.index_cache.skipped_bytes == 4 * 24 + 12);
    assert(slots.rebased_indices == 18);

    // An abandoned pass must not make unsubmitted data a cache hit. An empty
    // pass may follow when all slots are invisible, before both reappear.
    slots.reset();
    assert(quad(a, 0.25f, 255) && quad(b, 0.75f, 128));
    slots.reset();
    slots.upload(setup);
    assert(quad(a, 0.25f, 255) && quad(b, 0.75f, 128));
    render();
    assert(pixel(8) == left && pixel(24) == overlap && pixel(40) == right);

    // One attachment now covers the previous two. Its raw local index bytes
    // are identical, but the old second half had base 4 instead of base 0.
    const uint16_t joined[] = {0, 1, 2, 2, 3, 0, 0, 1, 2, 2, 3, 0};
    const std::array<Positions, 2> joined_xy{a, b};
    std::array<Attributes, 2> joined_attributes;
    joined_attributes[0].fill({{255,255,255,255},0.25f,0.5f});
    joined_attributes[1].fill({{255,255,255,128},0.75f,0.5f});
    const auto previous_rebases = slots.rebased_indices;
    slots.reset();
    assert(slots.append(bytes(joined_xy.data()), bytes(joined_attributes.data()), 8, bytes(joined), 12));
    render();
    assert(pixel(8) == left && pixel(24) == left && pixel(40)[3] == 0);
    assert(slots.rebased_indices == previous_rebases + 12);
    slots.reset();
    assert(quad(a, 0.25f, 255) && quad(b, 0.75f, 128));
    render();
    assert(pixel(8) == left && pixel(24) == overlap && pixel(40) == right);
    assert(slots.rebased_indices == previous_rebases + 12 + 6);

    // Slot reappears at a different position with the same topology next pass.
    slots.reset();
    assert(quad(b, 0.75f, 255));
    render();
    assert(pixel(8)[3] == 0 && pixel(24)[1] == 255 && pixel(56)[3] == 0);
    while (quad(a, 0.25f, 255)) {}
    auto count = slots.index_count;
    assert(!quad(b, 0.75f, 255) && slots.index_count == count);
    slots.upload(setup);
    glBindVertexArray(slots.array);
    offset(0);
    clear();
    slots.draw(count - 6, 6);
    assert(pixel(8) == left && pixel(40)[3] == 0);
    assert(glGetError() == GL_NO_ERROR);
    glBindVertexArray(0);
    glDeleteBuffers(1, &instance);
    glDeleteTextures(1, &page);
    glDeleteProgram(program);
    return handles;
}
} // namespace

int main() {
    Attributes invisible{};
    assert(Sts2Spine::transparent(bytes(invisible.data()), 4));
    invisible[3].rgba[3] = 1;
    assert(!Sts2Spine::transparent(bytes(invisible.data()), 4));
    assert(Sts2Spine::valid_indices(bytes(topology), 6, 4));
    assert(!Sts2Spine::valid_indices(bytes(topology), 6, 3));
    float one[] = {1,0,0,1,0,0}, moved[] = {1,0,0,1,0,0.001f};
    float white[] = {1,1,1,1}, faded[] = {1,1,1,0.99f};
    assert(Sts2Spine::same_instance(one, one, white, white));
    assert(!Sts2Spine::same_instance(one, moved, white, white));
    assert(!Sts2Spine::same_instance(one, one, white, faded));
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &count) && count == 1);
    const EGLint pbuffer[] = {EGL_WIDTH,64,EGL_HEIGHT,16,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, pbuffer);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    const auto handles = exercise();
    assert(!glIsVertexArray(handles.vao) && !glIsBuffer(handles.xy));
    assert(!glIsBuffer(handles.attributes) && !glIsBuffer(handles.indices));
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    puts("PASS: GLES Spine stream: xy-only poses, static cache hits, tint, atlas, overlap, transforms, clipping, rebasing, reset, overflow and GL cleanup.");
}
