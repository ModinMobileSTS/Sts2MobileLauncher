// c++ -std=c++17 -O2 -I"$G" test-adaptive-mips.cpp -lEGL -lGLESv2
// EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 ./a.out ["$PC_PCK" ...]
#include <EGL/egl.h>
#include "drivers/gles3/storage/sts2_minify_gl.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

namespace {
using namespace Sts2Minify;
struct Pixel { unsigned char r, g, b, a; };
constexpr Pixel blue{0, 0, 255, 255}, red{255, 0, 0, 255};
constexpr Region card{1, 1, 250, 190};

void policy() {
    assert(classify(U"res://images/atlases/card_atlas_1.png", 4032, 3840) == PAGE);
    assert(classify(U"res://images/atlases/ui_atlas_1.png", 4032, 3840) == NONE);
    assert(classify(U"res://images/packed/card_portraits/colorless/alchemize.png", 1000, 760) == SINGLE);
    assert(classify(U"res://images/packed/blitz/entry_card_upgrade.png", 800, 800) == SINGLE);
    assert(classify(U"res://images/packed/card_portraits/../x.png", 800, 800) == NONE);
    assert(classify(U"res://images/rooms/encounter.png", 1000, 760) == NONE);
    assert(classify(U"res://mods/images/atlases/card_atlas_1.png", 4032, 3840) == NONE);
    assert(classify(U"res://images/packed/card_portraits/x.png", 2048, 2048) == NONE);
    assert(card.allowed(PAGE, 4032, 3840) && !card.allowed(SINGLE, 4032, 3840));
    for (Region r : {Region{0,0,4032,3840}, Region{0,1,250,190}, Region{1,1,250,189}, Region{1,1,250,351}, Region{1,3841,250,190}})
        assert(!r.allowed(PAGE, 4032, 3840));
    assert(card.reduced(200,0,0,152) && card.reduced(0,-200,152,0));
    assert(!card.reduced(250,0,0,190) && !card.reduced(500,0,0,380));
    assert(!card.reduced(50,0,0,152) && !card.reduced(100,0,35,76) && !card.reduced(NAN,0,0,76));
    Region single{0,0,1000,760};
    assert(single.reduced(500,0,0,380) && !single.reduced(800,0,0,608));
}

GLuint make_program() {
    GLuint id = glCreateProgram();
    auto attach = [&](GLenum type, const char *src) {
        GLuint shader = glCreateShader(type);
        glShaderSource(shader, 1, &src, nullptr);
        glCompileShader(shader);
        glAttachShader(id, shader);
        glDeleteShader(shader);
    };
    attach(GL_VERTEX_SHADER, R"(#version 300 es
out highp vec2 uv;
void main() {
    uv = vec2(gl_VertexID == 1 ? 2. : 0., gl_VertexID == 2 ? 2. : 0.);
    gl_Position = vec4(uv * 2. - 1., 0., 1.);
})");
    attach(GL_FRAGMENT_SHADER, R"(#version 300 es
precision highp float;
in vec2 uv;
uniform highp sampler2D art;
uniform vec4 region;
out vec4 color;
void main() { color = texture(art, uv * region.zw + region.xy); }
)");
    glLinkProgram(id);
    GLint linked;
    glGetProgramiv(id, GL_LINK_STATUS, &linked);
    assert(linked);
    glUseProgram(id);
    return id;
}

GLuint program;
std::vector<Pixel> draw(GLuint id, int width, int height, float u=0, float v=0, float du=1, float dv=1) {
    glViewport(0, 0, width, height);
    glBindTexture(GL_TEXTURE_2D, id);
    glUniform4f(glGetUniformLocation(program, "region"), u, v, du, dv);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    std::vector<Pixel> pixels(width * height);
    glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels.data());
    assert(glGetError() == GL_NO_ERROR);
    return pixels;
}

GLuint upload(int w, int h, const Pixel *pixels) {
    GLuint id;
    glGenTextures(1, &id);
    glBindTexture(GL_TEXTURE_2D, id);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
    return id;
}

void generated(uint64_t frame) {
    if (!cache.finish(frame, true)) {
        std::fprintf(stderr, "GLES refused mip generation, GL error 0x%x\n", glGetError());
        std::abort();
    }
}

GLuint warm(GLuint source, Region rect, uint64_t start) {
    for (uint64_t frame = start; frame < start+4; ++frame) {
        assert(!cache.request(frame, source, rect));
        generated(frame);
    }
    return cache.request(start+4, source, rect);
}

void gallery() {
    std::vector<Pixel> input(504*192, blue);
    for (int y=1; y<=190; ++y) for (int x=1; x<=250; ++x)
        input[y*504+x] = x%5 == 0 ? Pixel{0,255,0,255} : red;
    GLuint id = upload(504, 192, input.data());
    GLuint sampler;
    glGenSamplers(1, &sampler);
    glBindSampler(0, sampler);
    glEnable(GL_BLEND);
    glEnable(GL_SCISSOR_TEST);
    glScissor(0, 0, 2, 3);
    glColorMask(GL_FALSE, GL_TRUE, GL_FALSE, GL_TRUE);
    glViewport(1, 2, 3, 4);
    glActiveTexture(GL_TEXTURE1);
    for (int i=0; i<50; ++i) assert(!cache.request(1,id,card));
    generated(1);
    assert(cache.bytes == 0);
    GLuint first = warm(id, card, 3);
    assert(first);
    GLint state[4];
    glGetIntegerv(GL_VIEWPORT, state);
    assert(state[0]==1 && state[1]==2 && state[2]==3 && state[3]==4);
    glGetIntegerv(GL_ACTIVE_TEXTURE, state);
    assert(state[0] == GL_TEXTURE1 && glIsEnabled(GL_BLEND) && glIsEnabled(GL_SCISSOR_TEST));
    glGetIntegerv(GL_CURRENT_PROGRAM, state);
    assert(GLuint(state[0]) == program);
    glActiveTexture(GL_TEXTURE0);
    glGetIntegerv(GL_SAMPLER_BINDING, state);
    assert(GLuint(state[0]) == sampler);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, state);
    assert(GLuint(state[0]) == id);
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, state);
    assert(state[0] == 0);
    glGetTexParameteriv(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, state);
    assert(state[0] == GL_LINEAR);
    glGetIntegerv(GL_COLOR_WRITEMASK, state);
    assert(!state[0] && state[1] && !state[2] && state[3]);
    glColorMask(1, 1, 1, 1);
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDeleteSamplers(1, &sampler);
    for (int level=0; level<3; ++level) {
        int width = 200 >> level;
        float uv[] = {1.f/504, 1.f/192, 250.f/504, 190.f/192};
        use_region_uv(uv);
        auto result = draw(first, width, 152 >> level, uv[0], uv[1], uv[2], uv[3]);
        for (int i=0; i<int(result.size()); ++i) {
            // Last source texel of each five-pixel strip is green. All
            // outside texels are blue, including the one-pixel gutter.
            int g = i % (4>>level) == (4>>level)-1 ? (204 >> level) : 0;
            assert(result[i].b == 0 && result[i].a == 255 && std::abs(result[i].g-g) <= 1);
        }
    }
    auto full = draw(id,250,190,1.f/504,1.f/192,250.f/504,190.f/192);
    assert(full[3].r == 255 && full[4].g == 255 && full.back().g == 255);
    GLuint second = warm(id, {253,1,250,190}, 9);
    assert(second && second != first && draw(second,50,38)[0].b == 255);
    assert(cache.request(15,id,card) == first);
    Art kind = PAGE;
    cache.invalidate(id, kind);
    assert(kind == NONE && !glIsTexture(first) && !glIsTexture(second) && !cache.bytes);
    std::fill(input.begin(), input.end(), blue);
    glBindTexture(GL_TEXTURE_2D,id);
    glTexSubImage2D(GL_TEXTURE_2D,0,0,0,504,192,GL_RGBA,GL_UNSIGNED_BYTE,input.data());
    assert(draw(warm(id,card,16),200,152)[0].b == 255);
    cache.finish(21,false);
    assert(!cache.bytes);
    glDeleteTextures(1,&id);
}

void alpha_and_budget() {
    Region rect{0,0,1024,1024};
    std::vector<Pixel> data(1024*1024, red);
    for (size_t i=1; i<data.size(); i+=2) data[i] = Pixel{0,255,255,0};
    GLuint ids[12];
    for (GLuint &id : ids) id = upload(1024,1024,data.data());
    unsigned count = 0;
    for (int frame=1; frame<=18; ++frame) {
        for (GLuint id : ids) cache.request(frame,id,rect);
        generated(frame);
        unsigned live = 0;
        for (GLuint id : ids) {
            GLuint mip = cache.request(frame,id,rect);
            if (!mip) continue;
            if (frame==4) {
                Pixel p = draw(mip,128,128)[0];
                assert(p.r == 255 && p.g == 0 && p.b == 0 && std::abs(p.a-128) <= 1);
            }
            ++live;
        }
        assert(cache.bytes <= Cache::BUDGET && live <= count+1);
        if (frame <= 3) assert(live == 0);
        if (frame == 4) assert(live == 1);
        count = live;
    }
    assert(count > 1 && count < 12);
    for (int i=19; i<=175; ++i) generated(i);
    assert(!cache.bytes);
    for (int i=176; i<=179; ++i) cache.request(i,ids[0],rect);
    Art kind = SINGLE;
    cache.invalidate(ids[0],kind);
    generated(179);
    assert(!cache.bytes);
    cache.clear();
    glDeleteTextures(12,ids);
}

// Use the PC file directly: a re-export can preserve the import path but
// change every BC7 block. Only load the selected sprites/imports and BC7 page.
std::string load(std::ifstream &pack, const std::string &path) {
    auto read = [&](auto &n) { pack.read(reinterpret_cast<char *>(&n), sizeof(n)); assert(pack); };
    uint32_t magic, version, count;
    uint64_t base, table;
    pack.seekg(0);
    read(magic); read(version);
    assert(magic == 0x43504447 && version == 3);
    pack.seekg(24);
    read(base); read(table);
    pack.seekg(table);
    read(count);
    std::string name;
    for (uint32_t i=0; i<count; ++i) {
        uint32_t len;
        read(len);
        assert(len && len <= 131072);
        name.resize(len);
        pack.read(name.data(),len);
        if (path == name.c_str()) {
            uint64_t off, size;
            read(off); read(size);
            assert(size < 20*1024*1024);
            std::string data(size,'\0');
            pack.seekg(base+off);
            pack.read(data.data(),size);
            assert(pack);
            return data;
        }
        pack.ignore(36);
    }
    std::abort();
}

bool stock(std::ifstream &pack, const std::string &card_name) {
    const auto sprite = load(pack, "images/atlases/card_atlas.sprites/"+card_name+".tres");
    const auto start = sprite.find("res://images/atlases/card_atlas_");
    assert(start != std::string::npos);
    const auto page = sprite.substr(start,sprite.find('"',start)-start);
    Region r;
    assert(std::sscanf(sprite.c_str()+sprite.find("region = Rect2"), "region = Rect2(%d, %d, %d, %d)", &r.x,&r.y,&r.w,&r.h) == 4);
    const auto meta = load(pack,page.substr(6)+".import");
    std::string key = "path.bptc=\"res://";
    size_t pos = meta.find(key)+key.size();
    auto data = load(pack,meta.substr(pos,meta.find('"',pos)-pos));
    auto field = [&](int offset) { uint32_t value; std::memcpy(&value,data.data()+offset,4); return value; };
    const int w=field(8), h=field(12);
    assert(data.substr(0,4) == "GST2" && field(44)==0 && field(48)==22);
    // 106–108 pack this Silent card in a padded page. The normal grid
    // should fall back for that page, but still use the Necrobinder page.
    if (field(40) != uint32_t(w+(h<<16))) return false;
    assert(data.size() == size_t(52+w*h) && r.allowed(classify(std::u32string(page.begin(),page.end()),w,h),w,h));
    if (!std::strstr(reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS)),"GL_EXT_texture_compression_bptc")) {
        std::puts("BC7 unavailable: checked original upload and grid only");
        return true;
    }
    GLuint id;
    glGenTextures(1,&id);
    glBindTexture(GL_TEXTURE_2D,id);
    glCompressedTexImage2D(GL_TEXTURE_2D,0,0x8E8C,w,h,0,w*h,data.data()+52);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    auto src = draw(id,r.w,r.h,float(r.x)/w,float(r.y)/h,float(r.w)/w,float(r.h)/h);
    auto mip = draw(warm(id,r,1),200,152);
    unsigned tested = 0;
    for (int y=0; y<152; ++y) for (int x=0; x<200; ++x) {
        int q = (y+y/4)*250+x+x/4;
        auto a=src[q], b=src[q+1], c=src[q+250], d=src[q+251];
        if (std::min({a.a,b.a,c.a,d.a}) < 255) continue;
        int fx=x%4+1, fy=y%4+1;
        int value=((a.r*(5-fx)+b.r*fx)*(5-fy)+(c.r*(5-fx)+d.r*fx)*fy+12)/25;
        assert(std::abs(mip[y*200+x].r-value) <= 2);
        ++tested;
    }
    assert(tested > 25000);
    cache.clear();
    glDeleteTextures(1,&id);
    std::printf("PASS: original BC7 %s, per-pixel 5:4 box reference\n",card_name.c_str());
    return true;
}
}

int main(int argc, char **argv) {
    policy();
    EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    assert(eglInitialize(display, nullptr, nullptr));
    EGLConfig config;
    EGLint count;
    const EGLint attrs[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT,
                            EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
    assert(eglChooseConfig(display,attrs,&config,1,&count) && count == 1);
    const EGLint size[] = {EGL_WIDTH,512,EGL_HEIGHT,512,EGL_NONE};
    EGLSurface surface = eglCreatePbufferSurface(display, config, size);
    const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
    EGLContext context = eglCreateContext(display,config,EGL_NO_CONTEXT,version);
    assert(eglMakeCurrent(display,surface,surface,context));
    program = make_program();
    gallery();
    alpha_and_budget();
    for (int i=1; i<argc; ++i) {
        std::ifstream pack(argv[i], std::ios::binary);
        assert(stock(pack,"silent/strike_silent") || stock(pack,"necrobinder/strike_necrobinder"));
    }
    glDeleteProgram(program);
    eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
    eglDestroyContext(display,context);
    eglDestroySurface(display,surface);
    eglTerminate(display);
    std::puts("PASS: adaptive mip sampling, atlas isolation, zoom, straight alpha, hotness, budgets, invalidation and GLES state");
}
