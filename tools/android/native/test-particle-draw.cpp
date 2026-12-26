// Pass the patched Godot drivers/gles3/shaders directory as argv[1].
// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include "sts2_particle_draw.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iterator>
#include <sstream>
#include <string>

namespace {
constexpr int width = 128, height = 96, count = 3;
using Image = std::array<uint8_t, width * height * 4>;
struct Emitter {
    int amount = count, fixed_fps = 30, userdata_count = 0;
    bool interpolate = true, use_local_coords = true, trails_enabled = false, has_subemitter = false;
    bool has_sdf_collision = false, has_collision_cache = false, restart_request = false, clear = false, inactive = false;
    float interp_to_end = 0, request_process_time = 0;
    struct { bool is_empty() const { return true; } } collisions;
};

void policy() {
    auto allowed = [](Emitter p, bool enabled = true, bool local2d = true, bool stock = true) {
        Sts2ParticleDraw draw;
        draw.stock = stock;
        draw.record(true);
        return draw.begin(p, enabled, local2d);
    };
    assert(allowed({}));
    assert(!allowed({}, false)); // power saving off
    assert(!allowed({}, true, false)); // 3D, reverse lifetime or aligned
    assert(!allowed({}, true, true, false)); // unknown process shader
    Emitter p;
    p.interpolate = false; assert(!allowed(p));
    p = {}; p.use_local_coords = false; assert(!allowed(p));
    p = {}; p.fixed_fps = 0; assert(!allowed(p));
    p = {}; p.restart_request = true; assert(!allowed(p));
    p = {}; p.trails_enabled = true; assert(!allowed(p));
    p = {}; p.has_sdf_collision = true; assert(!allowed(p));
    p = {}; p.request_process_time = 1; assert(!allowed(p));
    p = {}; p.userdata_count = 1; assert(!allowed(p));

    const std::u32string prefix = U"shader_type canvas_item;\nrender_mode ";
    const std::u32string body(Sts2ParticleDraw::FLIPBOOK);
    auto accepted = [&](const std::u32string &code) { return Sts2ParticleDraw::flipbook(code, prefix); };
    for (auto mode : {U"blend_mix", U"blend_add", U"blend_add,unshaded", U"blend_mix,unshaded"}) {
        assert(accepted(prefix + mode + U";\n" + body));
    }
    for (auto mode : {U"blend_sub", U"blend_mul", U"blend_premul_alpha", U"blend_disabled", U"blend_mix,light_only"}) {
        assert(!accepted(prefix + mode + U";\n" + body));
    }
    std::u32string custom = prefix + U"blend_mix;\n" + body;
    assert(!accepted(custom + U"void fragment() { COLOR.a = 1.0; }\n"));
    custom.replace(custom.find(U"VERTEX.xy"), 9, U"COLOR.rg ");
    assert(!accepted(custom));
}

std::string source(const std::string &file) {
    std::ifstream in(file);
    assert(in);
    return std::string(std::istreambuf_iterator<char>(in), {});
}

// Compile both actual canvas stages. The generated flipbook is already GLSL
// apart from the Godot built-in names and the wrapper around the vertex body.
std::string stage(const std::string &root, bool copy, bool android, bool fragment, bool animated) {
    std::istringstream input(source(root + (copy ? "/particles_copy.glsl" : "/canvas.glsl")));
    std::string code = "#version 300 es\nprecision highp float;\nprecision highp int;\n";
    if (android) code += "#define STS2_PARTICLE_DRAW\n";
    if (!copy) code += "#define DISABLE_LIGHTING\n#define USE_ATTRIBUTES\n#define USE_INSTANCING\n#define MAX_GLOBAL_SHADER_UNIFORMS 256\n";
    std::string line;
    bool active = false;
    while (std::getline(input, line)) {
        if (line == "#[vertex]") { active = !fragment; continue; }
        if (line == "#[fragment]") { active = fragment; continue; }
        if (!active || line == "#MATERIAL_UNIFORMS") continue;
        if (line == "#GLOBALS") {
            if (animated && !fragment) {
                code += "#define VERTEX vertex\n#define UV uv\n#define INSTANCE_CUSTOM instance_custom\n";
                const auto body = Sts2ParticleDraw::FLIPBOOK;
                code.append(body.begin(), body.begin() + body.find(U"void vertex()"));
            }
            continue;
        }
        if (line.find("#CODE :") == 0) {
            if (animated && line == "#CODE : VERTEX") {
                const auto body = Sts2ParticleDraw::FLIPBOOK;
                code.append(body.begin() + body.find(U'{'), body.end());
            }
            continue;
        }
        if (line.compare(0, 10, "#include \"") == 0) {
            code += source(root + "/" + line.substr(10, line.size() - 11)) + "\n";
        } else {
            code += line + "\n";
        }
    }
    return code;
}

GLuint shader(GLenum type, const std::string &code) {
    GLuint id = glCreateShader(type);
    const char *text = code.c_str();
    glShaderSource(id, 1, &text, nullptr);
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

GLuint program(const std::string &root, bool copy, bool android, bool animated = false) {
    GLuint id = glCreateProgram();
    GLuint vs = shader(GL_VERTEX_SHADER, stage(root, copy, android, false, animated));
    GLuint fs = shader(GL_FRAGMENT_SHADER, stage(root, copy, android, true, animated));
    glAttachShader(id, vs);
    glAttachShader(id, fs);
    if (copy) {
        const char *outputs[] = {"out_xform_1", "out_xform_2", "instance_color_custom_data"};
        glTransformFeedbackVaryings(id, 3, outputs, GL_INTERLEAVED_ATTRIBS);
    }
    glLinkProgram(id);
    GLint ok;
    glGetProgramiv(id, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log[2048];
        glGetProgramInfoLog(id, sizeof(log), nullptr, log);
        std::fprintf(stderr, "%s\n", log);
    }
    assert(ok);
    glDeleteShader(vs);
    glDeleteShader(fs);
    return id;
}

struct Process {
    float rgba[4], velocity[3];
    uint32_t flags;
    float custom[4], x[4], y[4];
};
static_assert(sizeof(Process) == 80);

void exercise(const std::string &root) {
    const GLuint pack = program(root, true, true), canvas = program(root, false, true);
    const GLuint old_pack = program(root, true, false), old_canvas = program(root, false, false);
    const GLuint flipbook = program(root, false, true, true);
    GLuint texture;
    glGenTextures(1, &texture);
    glBindTexture(GL_TEXTURE_2D, texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    const uint8_t atlas[] = {255,255,255,255, 255,0,0,255, 0,255,0,255, 0,0,255,255};
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 4, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, atlas);
    glUseProgram(flipbook);
    glUniform1i(glGetUniformLocation(flipbook, "particles_anim_h_frames"), 4);
    glUniform1i(glGetUniformLocation(flipbook, "particles_anim_v_frames"), 1);
    glViewport(0, 0, width, height);
    glClearColor(0, 0, 0, 0);
    GLuint arrays[2], buffers[7];
    glGenVertexArrays(2, arrays);
    glGenBuffers(7, buffers);
    GLuint front = buffers[0], back = buffers[1];
    const GLuint reference = buffers[2], process = buffers[3], quad = buffers[4], data = buffers[5], ubo = buffers[6];
    for (GLuint id : {front, back, reference}) {
        glBindBuffer(GL_ARRAY_BUFFER, id);
        glBufferData(GL_ARRAY_BUFFER, count * 48, nullptr, GL_DYNAMIC_COPY);
    }
    Process pose[count] = {
        {{1,.25f,0,1}, {480,240,0}, 1, {1,2,3,4}, {1,0,0,12}, {0,1,0,12}},
        {{0,1,0,.5f}, {-240,-120,0}, 3, {0,1,2,3}, {0,-1,0,80}, {1,0,0,44}},
        {{0,0,1,1}, {0,0,0}, 2, {}, {1,0,0,102}, {0,1,0,12}},
    };
    auto upload = [&] {
        glBindBuffer(GL_ARRAY_BUFFER, process);
        glBufferData(GL_ARRAY_BUFFER, sizeof(pose), pose, GL_DYNAMIC_COPY);
    };
    glBindVertexArray(arrays[0]);
    upload();
    for (uintptr_t j = 0; j < 5; ++j) {
        glEnableVertexAttribArray(j);
        glVertexAttribPointer(j, 4, GL_FLOAT, GL_FALSE, sizeof(Process), reinterpret_cast<const void *>(16 * j));
    }
    const float identity[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
    auto feedback = [&](GLuint program, GLuint dest, float remainder) {
        glUseProgram(program);
        if (remainder >= 0) glUniformMatrix4fv(glGetUniformLocation(program, "inv_emission_transform"), 1, GL_FALSE, identity);
        glUniform1f(glGetUniformLocation(program, "frame_remainder"), remainder);
        glUniform1ui(glGetUniformLocation(program, "align_mode"), 0);
        glBindVertexArray(arrays[0]);
        glEnable(GL_RASTERIZER_DISCARD);
        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, dest);
        glBeginTransformFeedback(GL_POINTS);
        glDrawArrays(GL_POINTS, 0, count);
        glEndTransformFeedback();
        glBindBufferBase(GL_TRANSFORM_FEEDBACK_BUFFER, 0, 0);
        glDisable(GL_RASTERIZER_DISCARD);
        assert(glGetError() == GL_NO_ERROR);
    };

    glBindVertexArray(arrays[1]);
    glBindBuffer(GL_ARRAY_BUFFER, quad);
    const float corners[] = {-2,-2, 2,-2, -2,2, 2,2};
    glBufferData(GL_ARRAY_BUFFER, sizeof(corners), corners, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glBindBuffer(GL_ARRAY_BUFFER, data);
    glEnableVertexAttribArray(14);
    glVertexAttribIPointer(14, 4, GL_UNSIGNED_INT, 128, reinterpret_cast<const void *>(96));
    glVertexAttribDivisor(14, count);
    for (GLuint i : {1, 2, 5}) {
        glEnableVertexAttribArray(i);
        glVertexAttribDivisor(i, 1);
    }
    float uniforms[1024] = {};
    std::memcpy(uniforms, identity, sizeof(identity));
    std::memcpy(uniforms + 16, identity, sizeof(identity));
    uniforms[16] = 2.f / width;
    uniforms[21] = 2.f / height;
    uniforms[28] = uniforms[29] = -1;
    uniforms[48] = uniforms[49] = uniforms[50] = uniforms[51] = 1;
    glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);
    glBufferData(GL_UNIFORM_BUFFER, sizeof(uniforms), uniforms, GL_STATIC_DRAW);
    for (GLuint p : {canvas, old_canvas, flipbook}) {
        glUniformBlockBinding(p, glGetUniformBlockIndex(p, "CanvasData"), 0);
    }
    auto render = [&](GLuint p, GLuint instance, float remainder, bool velocity, bool rotated = false, bool cull = false) {
        glUseProgram(p);
        glUniform1ui(glGetUniformLocation(p, "batch_flags"), (1u << 7) | (1u << 8) |
                (velocity ? Sts2ParticleDraw::BATCH_FLAG : 0) | (cull ? Sts2ParticleDraw::ZERO_ALPHA : 0));
        glBindVertexArray(arrays[1]);
        glVertexAttrib4f(3, 1, 1, 1, 1);
        if (rotated) glVertexAttrib4f(8, 0, 1, -1, 0);
        else glVertexAttrib4f(8, 1, 0, 0, 1);
        glVertexAttrib4f(9, rotated ? 90 : 0, 0, 0, 0);
        glVertexAttrib4f(10, 1, 1, 1, 1);
        float draw[32] = {};
        draw[24] = remainder;
        glBindBuffer(GL_ARRAY_BUFFER, data);
        glBufferData(GL_ARRAY_BUFFER, sizeof(draw), draw, GL_STREAM_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, instance);
        glVertexAttribPointer(1, 4, GL_FLOAT, GL_FALSE, 48, nullptr);
        glVertexAttribPointer(2, 4, GL_FLOAT, GL_FALSE, 48, reinterpret_cast<const void *>(16));
        glVertexAttribIPointer(5, 4, GL_UNSIGNED_INT, 48, reinterpret_cast<const void *>(32));
        glClear(GL_COLOR_BUFFER_BIT);
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count);
        Image pixels;
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
        assert(glGetError() == GL_NO_ERROR);
        return pixels;
    };
    auto baseline = [&](float remainder, bool rotated = false) {
        feedback(old_pack, reference, remainder);
        return render(old_canvas, reference, 0, false, rotated);
    };
    auto pixel = [](const Image &frame, int x, int y) { return &frame[4 * (x + y * width)]; };

    Sts2ParticleDraw draw;
    draw.stock = true;
    int copies = 0;
    auto copy = [&](float remainder) {
        ++copies;
        feedback(pack, front, remainder);
        return true;
    };
    auto step = [&](bool advanced) {
        assert(draw.begin(Emitter{}, true, true));
        assert(draw.update(front, back, advanced, copy));
        assert(draw.record(true));
    };
    // No implicit admission on a new emitter. After a normal canvas draw, four
    // 120 Hz presentations and a pause need only one packed upload at 30 Hz.
    assert(!draw.begin(Emitter{}, true, true));
    assert(draw.record(true));
    for (int tick : {0, 1, 2, 2, 3}) {
        step(tick == 0);
        const float time = tick / 120.f;
        const Image result = render(canvas, back, time, true);
        assert(copies == 1 && result == baseline(time));
        const auto red = pixel(result, 12 + 4 * tick, 12 + 2 * tick);
        const auto green = pixel(result, 80 - 2 * tick, 44 - tick);
        assert(red[0] == 255 && red[1] == 64 && red[3] == 255);
        // 0.5 is halfway between two UNORM8 codes. The two renders must
        // still agree byte-for-byte, including alpha, in the comparison above.
        assert(green[0] == 0 && green[1] == 255 && green[2] == 0 && (green[3] == 127 || green[3] == 128));
        assert(pixel(result, 102, 12)[3] == 0); // inactive despite nonzero flags
        assert(render(canvas, back, time, true, true) == baseline(time, true));
    }
    // A new simulated pose changes velocity, births and deaths atomically.
    pose[0].x[3] = 50;
    pose[0].velocity[0] = -480;
    pose[1].flags = 0;
    pose[2].flags = 1;
    upload();
    step(true);
    const float t = 1.f / 240;
    const Image expected = baseline(t);
    assert(copies == 2 && render(canvas, back, t, true) == expected);
    assert(pixel(expected, 48, 13)[0] == 255 && pixel(expected, 102, 12)[2] == 255);
    assert(pixel(expected, 79, 44)[3] == 0);

    // A second draw with lighting or a custom canvas shader must see the
    // ordinary format immediately, without invalidating the first command.
    assert(!draw.record(false));
    assert(draw.resolve(front, back, t, copy));
    assert(!draw.record(true));
    assert(draw.resolve(front, back, t, copy) && copies == 3);
    assert(render(canvas, draw.velocity_buffer, t, true) == expected);
    assert(render(old_canvas, back, 0, false) == expected);
    assert(render(canvas, back, t, false) == expected);
    assert(!draw.begin(Emitter{}, true, true));
    // Returning to the fast path between ticks must not reuse the ordinary
    // pose as a base, or add the old remainder a second time.
    assert(draw.record(true));
    step(false);
    assert(copies == 4 && render(canvas, back, 3 * t, true) == baseline(3 * t));

    // Feed the same live instance stream in both orders, without velocity
    // packing. With blending disabled, RGB exposes geometry even at alpha 0.
    pose[0] = {{1,1,1,0}, {}, 1, {0,0,.25f,0}, {4,0,0,24}, {0,1,0,24}};
    pose[1] = {{1,1,1,.5f}, {}, 1, {0,0,.5f,0}, {4,0,0,48}, {0,1,0,24}};
    pose[2] = {{1,1,1,1.f / 16384}, {}, 1, {0,0,1,0}, {4,0,0,72}, {0,1,0,24}};
    auto frame = [&](bool cull) { return render(flipbook, reference, 0, false, false, cull); };
    for (bool reverse : {false, true}) {
        pose[0].rgba[3] = reverse ? -0.f : 0.f;
        if (reverse) std::swap(pose[0], pose[2]);
        upload();
        feedback(pack, reference, 0);
        const Image normal = frame(false), reduced = frame(true);
        assert(pixel(normal, 24, 24)[0] == 255 && pixel(reduced, 24, 24)[0] == 0);
        assert(pixel(reduced, 48, 24)[1] == 255 && pixel(reduced, 72, 24)[2] == 255);
        glEnable(GL_BLEND);
        for (GLenum dst : {GL_ONE_MINUS_SRC_ALPHA, GL_ONE}) {
            glBlendFuncSeparate(GL_SRC_ALPHA, dst, dst == GL_ONE ? GL_SRC_ALPHA : GL_ONE, dst);
            assert(frame(true) == frame(false));
        }
        glDisable(GL_BLEND);
        if (reverse) std::swap(pose[0], pose[2]);
    }
    pose[0].rgba[3] = 1;
    upload();
    feedback(pack, reference, 0);
    assert(pixel(frame(true), 24, 24)[0] == 255);
    glDeleteTextures(1, &texture);
    glDeleteProgram(flipbook);
    glBindVertexArray(0);
    glUseProgram(0);
    glDeleteVertexArrays(2, arrays);
    glDeleteBuffers(7, buffers);
    for (GLuint p : {pack, canvas, old_pack, old_canvas}) glDeleteProgram(p);
}
} // namespace

int main(int argc, char **argv) {
    assert(argc == 2);
    policy();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint configs;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display, attrs, &config, 1, &configs) && configs == 1);
    const EGLint size[] = {EGL_WIDTH,width,EGL_HEIGHT,height,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, size);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, version);
    assert(eglMakeCurrent(display, surface, surface, context));
    exercise(argv[1]);
    assert(glGetError() == GL_NO_ERROR);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
    std::puts("PASS: GLES particle copy vs fused draw: clocks, rotation, skipped copies, respawn, fallback, re-entry and zero-alpha flipbooks.");
}
