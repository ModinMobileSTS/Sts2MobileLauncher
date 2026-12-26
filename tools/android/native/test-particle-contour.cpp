// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1; argv[1] is the v115 project.
// -I<godot>/drivers/gles3/storage -lEGL -lGLESv2 -lwebp -l:libcrypto.so.3
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <webp/decode.h>
#include "sts2_particle_contour.h"
#include "sts2_particle_draw.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <string>
#include <vector>

extern "C" unsigned char *SHA256(const unsigned char *, size_t, unsigned char *);

namespace {
using namespace Sts2ParticleContour;
using Bytes = std::vector<uint8_t>;
constexpr int width = 832, height = 272;
constexpr Vertex quad[] = {{0,0}, {1,0}, {1,1}, {0,1}};
constexpr uint16_t indices[] = {0,1,2,0,2,3};

Bytes upload(const std::filesystem::path &project, bool etc2) {
    for (const auto &file : std::filesystem::directory_iterator(project / ".godot/imported")) {
        const std::string name = file.path().filename();
        if (name.find(etc2 ? "fire_texture_2.png-" : "sand_cloud.png-") != 0 ||
                name.find(etc2 ? ".etc2.ctex" : ".ctex") == std::string::npos) continue;
        std::ifstream in(file.path(), std::ios::binary);
        in.seekg(etc2 ? 52 : 56);
        Bytes bytes(std::istreambuf_iterator<char>(in), {});
        if (!etc2) {
            int w, h;
            uint8_t *rgba = WebPDecodeRGBA(bytes.data(), bytes.size(), &w, &h);
            assert(rgba && w == 800 && h == 200);
            bytes.assign(rgba, rgba + w * h * 4);
            WebPFree(rgba);
        }
        assert(bytes.size() == (etc2 ? 160000 : 640000));
        uint8_t digest[32];
        assert(known(SHA256(bytes.data(), bytes.size(), digest), etc2));
        assert(!known(digest, !etc2));
        bytes[3] ^= 1;
        assert(!known(SHA256(bytes.data(), bytes.size(), digest), etc2));
        bytes[3] ^= 1;
        // Verify the bound independently on every cell in every frame,
        // including alpha=1 and all blocks with any EAC alpha bits set.
        const int side = etc2 ? 50 : 200;
        for (int frame = 0; frame < 4; ++frame) {
            int nearest = 2 * side;
            for (int y = 0; y < side; ++y) for (int x = 0; x < side; ++x) {
                int i = (y * 4 + frame) * side + x;
                if (etc2 ? !memcmp(bytes.data() + 16*i, "\0\0\0\0\0\0\0", 8) : !bytes[4*i+3]) continue;
                nearest = std::min(nearest, std::min(x, side-1-x) + std::min(y, side-1-y));
            }
            assert(nearest < side && nearest * (200 / side) >= 200 * cut + 3);
        }
        return bytes;
    }
    std::abort();
}

GLuint program() {
    // Exercise the same generated CanvasItemMaterial vertex body, including
    // custom.z, clamping and looping, with real std140 material updates.
    const auto body = Sts2ParticleDraw::FLIPBOOK;
    std::string vs = R"(#version 300 es
layout(location=0) in vec2 xy;
layout(location=4) in vec2 uv;
layout(std140) uniform Material {int particles_anim_h_frames; int particles_anim_v_frames; bool particles_anim_loop;};
uniform float phase;
uniform vec2 axis;
out highp vec2 coord;
out highp vec4 tint;
void main() {
    vec2 VERTEX=xy, UV=uv;
    vec4 INSTANCE_CUSTOM=vec4(0.,0.,phase+float(gl_InstanceID)*0.25,0.);
)";
    vs.append(body.begin() + body.find(U'{'), body.end());
    vs += R"(
    coord=UV;
    tint=gl_InstanceID==0 ? vec4(1.,0.8,0.6,0.75) : vec4(0.6,0.8,1.,0.45);
    VERTEX=mat2(axis,vec2(-axis.y,axis.x))*VERTEX;
    gl_Position=vec4((VERTEX+vec2(0.17+float(gl_InstanceID)*9.,0.31))/vec2(416.,136.),0.,1.);
})";
    const std::string fs = R"(#version 300 es
precision highp float;
uniform highp sampler2D sheet;
in vec2 coord;
in vec4 tint;
out vec4 color;
void main(){color=texture(sheet,coord)*tint;})";
    GLuint id = glCreateProgram();
    for (GLenum type : {GL_VERTEX_SHADER, GL_FRAGMENT_SHADER}) {
        GLuint shader = glCreateShader(type);
        const char *src = type == GL_VERTEX_SHADER ? vs.c_str() : fs.c_str();
        glShaderSource(shader, 1, &src, nullptr);
        glCompileShader(shader);
        GLint ok;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        assert(ok);
        glAttachShader(id, shader);
        glDeleteShader(shader);
    }
    glLinkProgram(id);
    GLint ok;
    glGetProgramiv(id, GL_LINK_STATUS, &ok);
    assert(ok);
    glUniformBlockBinding(id, glGetUniformBlockIndex(id, "Material"), 0);
    return id;
}

void check(const char *project) {
    struct Sheet {
        bool sts2_particle_shape = true, active = true, redraw_if_visible = false, is_proxy = false;
        bool is_render_target = false, render_target = false, is_from_native_handle = false;
        int width = 800, height = 200, alloc_width = 800, alloc_height = 200, mipmaps = 1;
    } sheet;
    assert(sampleable(sheet,true,true));
    assert(!sampleable(sheet,false,true) && !sampleable(sheet,true,false));
    sheet.width = 400; assert(!sampleable(sheet,true,true));
    sheet = {}; sheet.mipmaps = 2; assert(!sampleable(sheet,true,true));
    sheet = {}; sheet.is_proxy = true; assert(!sampleable(sheet,true,true));
    sheet = {}; sheet.render_target = true; assert(!sampleable(sheet,true,true));
    sheet = {}; sheet.sts2_particle_shape = false; assert(!sampleable(sheet,true,true));
    const std::u32string prefix = U"shader_type canvas_item;\nrender_mode ";
    const auto standard = prefix + U"blend_mix;\n" + std::u32string(Sts2ParticleDraw::FLIPBOOK);
    assert(Sts2ParticleDraw::flipbook(standard,prefix));
    assert(!Sts2ParticleDraw::flipbook(standard + U"void fragment(){COLOR.a=1.0;}\n",prefix));
    float xy[] = {-400,-100,400,-100,400,100,-400,100};
    float uv[] = {0,0,1,0,1,1,0,1};
    assert(stock_quad(xy,uv,indices));
    uv[0] = 0.25f;
    assert(!stock_quad(xy,uv,indices));
    float area = 0;
    for (size_t i = 2; i < std::size(strip); ++i) {
        auto a = strip[i-2], b = strip[i-1], c = strip[i];
        area += std::abs((b.x-a.x)*(c.y-a.y)-(b.y-a.y)*(c.x-a.x))/2;
    }
    assert(area > 0.9f*160000 && area < 0.91f*160000);
    GLuint vao[2], buffers[4], tex, p = program();
    glUseProgram(p);
    glGenVertexArrays(2, vao);
    glGenBuffers(4, buffers);
    for (int i : {0,1}) {
        glBindVertexArray(vao[i]);
        glBindBuffer(GL_ARRAY_BUFFER, buffers[i]);
        glBufferData(GL_ARRAY_BUFFER, i ? sizeof(strip) : sizeof(quad), i ? strip : quad, GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0,2,GL_FLOAT,GL_FALSE,sizeof(Vertex),nullptr);
        glEnableVertexAttribArray(4);
        glVertexAttribPointer(4,2,GL_FLOAT,GL_FALSE,sizeof(Vertex),reinterpret_cast<void *>(offsetof(Vertex,u)));
    }
    glBindVertexArray(vao[0]);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[2]);
    glBufferData(GL_ELEMENT_ARRAY_BUFFER,sizeof(indices),indices,GL_STATIC_DRAW);
    glBindBufferBase(GL_UNIFORM_BUFFER,0,buffers[3]);
    glGenTextures(1,&tex);
    glBindTexture(GL_TEXTURE_2D,tex);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
    glViewport(0,0,width,height);
    glEnable(GL_BLEND);
    glClearColor(0,0,0,0);
    auto render = [&](bool clipped) {
        glClear(GL_COLOR_BUFFER_BIT);
        glBindVertexArray(vao[clipped]);
        if (clipped) glDrawArraysInstanced(GL_TRIANGLE_STRIP,0,8,2);
        else glDrawElementsInstanced(GL_TRIANGLES,6,GL_UNSIGNED_SHORT,nullptr,2);
        Bytes out(width*height*4);
        glReadPixels(0,0,width,height,GL_RGBA,GL_UNSIGNED_BYTE,out.data());
        assert(glGetError()==GL_NO_ERROR);
        return out;
    };
    for (bool etc2 : {false,true}) {
        auto raw = upload(project,etc2);
        if (etc2) glCompressedTexImage2D(GL_TEXTURE_2D,0,GL_COMPRESSED_RGBA8_ETC2_EAC,800,200,0,raw.size(),raw.data());
        else glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,800,200,0,GL_RGBA,GL_UNSIGNED_BYTE,raw.data());
        for (int loop : {0,1}) {
            glBlendFuncSeparate(GL_SRC_ALPHA,loop ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA);
            Bytes previous;
            for (int frame : {0,1,2,3,4}) {
                glUniform1f(glGetUniformLocation(p,"phase"),frame * 0.25f);
                // Same live surface, from the original to a parent material
                // with a single frame, an incompatible grid, and back.
                Bytes original;
                for (int h : {4,1,2,4}) {
                    const int32_t ubo[] = {h,h==2 ? 2 : 1,loop,0};
                    glBufferData(GL_UNIFORM_BUFFER,sizeof(ubo),ubo,GL_DYNAMIC_DRAW);
                    const bool use = four_frames(ubo,sizeof(ubo));
                    assert(use == (h==4) && !four_frames(ubo,8));
                    glUniform2f(glGetUniformLocation(p,"axis"),h==4 ? 0.85f : 1.f,h==4 ? 0.29f : 0.f);
                    auto reference = render(false);
                    auto result = render(use);
                    assert(*std::max_element(reference.begin(),reference.end())>0);
                    for (size_t i=0;i<result.size();++i) assert(std::abs(int(reference[i])-result[i]) <= (use ? 2 : 0));
                    if (!etc2 && h==1) assert(render(true)!=reference); // stale cut loses sand pixels
                    if (h==4) {
                        if (original.empty()) original = std::move(result);
                        else assert(original==result);
                    }
                }
                if (frame>0 && frame<4) assert(previous!=original);
                previous = std::move(original);
            }
        }
    }
    glDeleteVertexArrays(2,vao);
    glDeleteBuffers(4,buffers);
    glDeleteTextures(1,&tex);
    glDeleteProgram(p);
    std::printf("PASS: original sand and ETC2 fire, %.2f%% coverage saved, animation, blending and live grid changes\n",100.f*(1-area/160000));
}
}

int main(int argc,char **argv) {
    assert(argc==2);
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display,nullptr,nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display,attrs,&config,1,&count) && count==1);
    const EGLint size[] = {EGL_WIDTH,width,EGL_HEIGHT,height,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display,config,size);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display,config,EGL_NO_CONTEXT,version);
    assert(eglMakeCurrent(display,surface,surface,context));
    check(argv[1]);
    eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
    eglDestroyContext(display,context);
    eglDestroySurface(display,surface);
    eglTerminate(display);
}
