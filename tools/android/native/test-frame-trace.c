// cc -std=gnu17 -Wall -Wextra -Werror -pthread tools/android/native/test-frame-trace.c -o /tmp/test-frame-trace && /tmp/test-frame-trace
#include <assert.h>
#include <pthread.h>
#include <time.h>

static long tick;
static int read_clock(clockid_t id, struct timespec *ts) {
    assert(id == CLOCK_BOOTTIME);
    ts->tv_sec = 0;
    ts->tv_nsec = tick;
    return 0;
}

#define clock_gettime read_clock
#include "../../../android/src/main/cpp/frame_trace.c"
#undef clock_gettime

#define TEXT(s) u##s, (int)(sizeof(u##s) / sizeof(uint16_t) - 1)

static void *background(void *unused) {
    (void)unused;
    assert(!sts2_trace_active_v1());
    assert(!sts2_trace_begin_v1());
    sts2_trace_context_v1(TEXT("wrong thread"), NULL, 0);
    sts2_trace_draw_v1(1, 1, 0, 0, 0, 0, 0, 0, NULL, 0, NULL, 0, NULL, 0);
    sts2_trace_alloc_v1(1, 2, 3, 4);
    sts2_trace_gc_v1(0, 0, 1, "worker", 5, 6);
    assert(!trace.gc_count && !trace.counters[0]);
    return NULL;
}

static void nesting_and_lifecycle(void) {
    assert(!sts2_trace_active_v1());
    assert(!sts2_trace_begin_v1());
    uint64_t first = start_epoch();
    assert(!sts2_trace_active_v1());
    begin_frame(first);
    sts2_trace_context_v1(TEXT("room"), TEXT("combat"));
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, background, NULL));
    assert(!pthread_join(thread, NULL));

    uint64_t outer = sts2_trace_begin_v1();
    tick = 5;
    uint64_t inner = sts2_trace_begin_v1();
    tick = 7;
    uint64_t recursive = sts2_trace_begin_v1();
    tick = 15;
    sts2_trace_end_v1(recursive, TEXT("load"), TEXT("res://slow"));
    tick = 18;
    sts2_trace_end_v1(inner, TEXT("load"), TEXT("res://fast"));
    tick = 25;
    sts2_trace_end_v1(outer, TEXT("build"), NULL, 0);
    const Trace *frame = finish_frame(first);
    assert(!sts2_trace_active_v1());
    assert(frame && frame->size == 2 && !frame->dropped);
    assert(frame->context.phase_length == 4 && frame->context.detail_length == 6);
    const Phase *load = &frame->phases[0];
    assert(load->count == 2 && load->total_ns == 13 && load->slowest_ns == 8);
    assert(load->slowest_start_ns == 7 && load->slowest_wall_ns == 8);
    assert(frame->phases[1].slowest_start_ns == 0 && frame->phases[1].slowest_wall_ns == 25);
    assert(load->label.detail_length == 10 && !memcmp(load->label.detail, u"res://slow", 20));
    assert(frame->phases[1].total_ns == 12);

    begin_frame(first);
    frame = finish_frame(first);
    assert(frame && !frame->size && frame->context.phase_length == 4);
    begin_frame(first);
    uint64_t stale = sts2_trace_begin_v1();
    begin_frame(first); // skipped EGL swap
    uint64_t current = sts2_trace_begin_v1();
    tick = 30;
    sts2_trace_end_v1(stale, TEXT("old"), NULL, 0);
    tick = 33;
    sts2_trace_end_v1(current, TEXT("new"), NULL, 0);
    frame = finish_frame(first);
    assert(frame && frame->size == 1 && frame->phases[0].total_ns == 8);
    begin_frame(first);
    assert(sts2_trace_begin_v1());
    stop_epoch(first);
    assert(!sts2_trace_active_v1() && !sts2_trace_begin_v1());
    assert(!finish_frame(first));
    uint64_t next = start_epoch();
    begin_frame(next);
    stop_epoch(first); // late stop from old foreground must not affect the new one
    assert(!finish_frame(first) && sts2_trace_active_v1());
    frame = finish_frame(next);
    assert(frame && !frame->context.phase_length && !frame->size && !frame->dropped);
    stop_epoch(next);
}

static void native_within_managed(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    uint64_t queue = sts2_trace_native_v1.begin();
    tick += 2;
    uint64_t managed = sts2_trace_begin_v1();
    tick += 3;
    uint64_t gc = sts2_trace_native_v1.begin();
    tick += 7;
    sts2_trace_native_v1.end(gc, "mono.gc_minor");
    sts2_trace_end_v1(managed, TEXT("card.play"), NULL, 0);
    sts2_trace_native_v1.end(queue, "sts2.messages");
    const Trace *frame = finish_frame(epoch);
    assert(frame && frame->size == 3 && !frame->dropped);
    assert(frame->phases[0].total_ns == 7 && !memcmp(frame->phases[0].label.phase, TEXT("mono.gc_minor") * 2));
    assert(frame->phases[1].total_ns == 3);
    assert(frame->phases[2].total_ns == 2 && !memcmp(frame->phases[2].label.phase, TEXT("engine.message_queue") * 2));
    stop_epoch(epoch);
    assert(!sts2_trace_native_v1.begin());
}

static void allocation_and_gc_evidence(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    sts2_trace_alloc_v1(50, 100, 10, 1);
    tick = 40;
    uint64_t scope = sts2_trace_native_v1.begin();
    tick = 52;
    char reason[] = "alloc failure";
    sts2_trace_gc_v1(1, 1, 2, reason, UINT64_C(5000000000), UINT64_C(4900000000));
    reason[0] = 'X';
    sts2_trace_native_v1.end(scope, "mono.gc_major");
    sts2_trace_alloc_v1(60, 175, 11, 2); // last of multiple draws
    const Trace *frame = finish_frame(epoch);
    assert(frame->counters[0] == 60 && frame->counters[1] == 175);
    assert(frame->counters[2] == 11 && frame->counters[3] == 2);
    assert(frame->gc_count == 1 && !strcmp(frame->reasons, "alloc failure"));
    assert(frame->gc[0] == 40 && frame->gc[1] == 52);
    assert(frame->gc[2] == 1 && frame->gc[3] == 1 && frame->gc[4] == 2);
    assert(frame->gc[5] == 5000000000 && frame->gc[6] == 4900000000);
    assert(frame->size == 1 && frame->phases[0].total_ns == 12 && !frame->dropped);
    begin_frame(epoch);
    char long_reason[REASON_BYTES + 20];
    memset(long_reason, 'x', sizeof(long_reason) - 1);
    long_reason[sizeof(long_reason) - 1] = 0;
    for (int i = 0; i <= MAX_GC; i++) {
        scope = sts2_trace_native_v1.begin();
        sts2_trace_gc_v1(1, 2, 2 + i, long_reason, 42, 0);
        sts2_trace_native_v1.end(scope, "mono.gc_major");
    }
    frame = finish_frame(epoch);
    assert(frame->counters[0] < 0 && frame->gc_count == MAX_GC + 1);
    assert(frame->gc[3] == 2 && frame->gc[4] == 2 && frame->gc[(MAX_GC - 1) * GC_WIDTH + 4] == MAX_GC + 1);
    assert(strlen(frame->reasons + (MAX_GC - 1) * REASON_BYTES) == REASON_BYTES - 1);
    assert(!frame->dropped && frame->phases[0].count == MAX_GC + 1);
    begin_frame(epoch);
    sts2_trace_alloc_v1(70, 180, 11, 2);
    sts2_trace_coreclr_v1(5000000000LL, 22, 31000000, 1);
    assert(trace.counters[4] == 5000000000LL && trace.counters[5] == 22);
    assert(trace.counters[6] == 31000000 && trace.counters[7] == 1);
    sts2_trace_selection_v1(3456, -1);
    sts2_trace_selection_v1(-1, 7900);
    assert(trace.counters[8] == 3456 && trace.counters[9] == 7900);
    sts2_trace_gc_v1(0, 0, 12, "minor", 20, 10);
    begin_frame(epoch); // skipped swap must not leak evidence
    frame = finish_frame(epoch);
    assert(frame->counters[0] < 0 && !frame->gc_count);
    assert(frame->counters[4] == -1);
    assert(frame->counters[8] == -1 && frame->counters[9] == -1);
    stop_epoch(epoch);
}

static int jit_descriptions;
static void describe_jit(const void *context, Sts2JitInfo *info) {
    jit_descriptions++;
    *info = *(const Sts2JitInfo *)context;
}

static void jit_evidence(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    tick = 0;
    uint64_t outer = sts2_trace_native_v1.begin();
    tick = 2000;
    uint64_t inner = sts2_trace_native_v1.begin();
    assert(sts2_trace_jit_v1.elapsed(outer) == -1);
    tick = 6000;
    int64_t ir = sts2_trace_jit_v1.elapsed(inner);
    uint64_t gc = sts2_trace_native_v1.begin();
    tick = 26000;
    sts2_trace_native_v1.end(gc, "mono.gc_minor");
    tick = 29000;
    int64_t opt = sts2_trace_jit_v1.elapsed(inner);
    tick = 31000;
    char method[] = "MoveNext";
    Sts2JitInfo info = { .assembly = "sts2", .type = "<Play>d__3", .method = method,
        .token = 0x0600abcd, .il_bytes = 410, .inflated = 1, .generic_class = 1, .shared = 1 };
    sts2_trace_jit_v1.end(inner, ir, opt, &info, describe_jit);
    method[0] = 'X';
    tick = 32000;
    assert(sts2_trace_jit_v1.elapsed(outer) == 3000);
    // More wall time, less exclusive time: never request a second description.
    sts2_trace_jit_v1.end(outer, -1, -1, NULL, describe_jit);
    const Trace *frame = finish_frame(epoch);
    assert(frame && frame->size == 2 && !frame->dropped && jit_descriptions == 1);
    const Phase *jit = &frame->phases[1];
    assert(!memcmp(jit->label.phase, TEXT("mono.jit") * 2));
    assert(jit->count == 2 && jit->total_ns == 12000 && jit->slowest_ns == 9000);
    assert(jit->slowest_start_ns == 2000 && jit->slowest_wall_ns == 29000);
    static const uint16_t expected[] = u"0x0600abcd ICS w=0 il=410 us=4/3/2 sts2!<Play>d__3::MoveNext";
    assert(jit->label.detail_length == (int)(sizeof(expected) / 2 - 1));
    assert(!memcmp(jit->label.detail, expected, sizeof(expected) - 2));

    begin_frame(epoch);
    uint64_t stale = sts2_trace_native_v1.begin();
    begin_frame(epoch);
    uint64_t scope = sts2_trace_native_v1.begin();
    sts2_trace_jit_v1.end(stale, -1, -1, NULL, describe_jit);
    tick += 5500;
    Sts2JitInfo failed = { .wrapper = 13, .il_bytes = -1, .dynamic = 1, .failed = 1 };
    sts2_trace_jit_v1.end(scope, -1, -1, &failed, describe_jit);
    frame = finish_frame(epoch);
    assert(frame && frame->size == 1 && !frame->dropped && jit_descriptions == 2);
    assert(!memcmp(frame->phases[0].label.detail, TEXT("0x00000000 DE w=13 il=? us=5/?/? ?!?::?") * 2));

    begin_frame(epoch);
    scope = sts2_trace_native_v1.begin();
    char long_name[DETAIL_LENGTH * 2];
    memset(long_name, 'a', sizeof(long_name) - 1);
    long_name[sizeof(long_name) - 1] = 0;
    info = (Sts2JitInfo){ .assembly = "mod\n!", .type = long_name, .method = long_name };
    sts2_trace_jit_v1.end(scope, 0, 0, &info, describe_jit);
    frame = finish_frame(epoch);
    assert(frame->phases[0].label.detail_length == DETAIL_LENGTH);
    assert(!memcmp(frame->phases[0].label.detail, TEXT("0x00000000 - w=0 il=0 us=0/0/0 mod?\?!") * 2));
    assert(frame->phases[0].label.detail[DETAIL_LENGTH - 1] == '~');
    begin_frame(epoch);
    scope = sts2_trace_native_v1.begin();
    stop_epoch(epoch);
    assert(sts2_trace_jit_v1.elapsed(scope) == -1);
    sts2_trace_jit_v1.end(scope, -1, -1, NULL, describe_jit);
    assert(jit_descriptions == 3 && !finish_frame(epoch));
}

static int shader_descriptions;
static int describe_shader(const void *context, uint16_t *out, int capacity) {
    shader_descriptions++;
    const uint16_t *text = context;
    int n = 0;
    while (n < capacity && text[n]) {
        out[n] = text[n];
        n++;
    }
    return n;
}

static void shader_evidence(void) {
    uint64_t epoch = start_epoch();
    assert(!sts2_trace_shader_v1.begin());
    begin_frame(epoch);
    uint64_t stale = sts2_trace_shader_v1.begin();
    begin_frame(epoch);
    tick = 0;
    uint64_t outer = sts2_trace_shader_v1.begin();
    sts2_trace_shader_v1.end(stale, 0, NULL, describe_shader);
    tick = 2;
    uint64_t binary = sts2_trace_shader_v1.begin();
    tick = 12;
    sts2_trace_shader_v1.end(binary, 1, u"CanvasShaderGLES3 cache=hit", describe_shader);
    tick = 13;
    sts2_trace_shader_v1.end(outer, 0, u"CanvasShaderGLES3 cache=missing_mask", describe_shader);
    uint64_t compile = sts2_trace_shader_v1.begin();
    tick = 19;
    uint16_t material[] = u"ParticlesShaderGLES3 cache=rejected sts2-ppm:42";
    sts2_trace_shader_v1.end(compile, 0, material, describe_shader);
    material[0] = 'X';
    compile = sts2_trace_shader_v1.begin();
    tick = 25;
    sts2_trace_shader_v1.end(compile, 0, NULL, describe_shader); // tie preserves first maximum
    const Trace *frame = finish_frame(epoch);
    assert(frame && frame->size == 2 && !frame->dropped && shader_descriptions == 3);
    const Phase *cache = &frame->phases[0], *source = &frame->phases[1];
    assert(!memcmp(cache->label.phase, TEXT("engine.shader_binary") * 2));
    assert(cache->count == 1 && cache->total_ns == 10 && cache->slowest_start_ns == 2);
    assert(!memcmp(cache->label.detail, TEXT("CanvasShaderGLES3 cache=hit") * 2));
    assert(!memcmp(source->label.phase, TEXT("engine.shader_compile") * 2));
    assert(source->count == 3 && source->total_ns == 15 && source->slowest_ns == 6);
    assert(source->slowest_start_ns == 13 && source->slowest_wall_ns == 6);
    assert(source->label.detail_length == (int)(sizeof(material) / sizeof(*material) - 1));
    assert(!memcmp(source->label.detail, TEXT("ParticlesShaderGLES3 cache=rejected sts2-ppm:42") * 2));

    begin_frame(epoch);
    uint16_t long_path[DETAIL_LENGTH + 1];
    for (int i = 0; i < DETAIL_LENGTH - 1; i++) long_path[i] = 'x';
    long_path[DETAIL_LENGTH - 1] = 0xd83d;
    long_path[DETAIL_LENGTH] = 0xde00;
    binary = sts2_trace_shader_v1.begin();
    tick++;
    sts2_trace_shader_v1.end(binary, 1, long_path, describe_shader);
    frame = finish_frame(epoch);
    assert(frame && frame->size == 1 && frame->phases[0].label.detail_length == DETAIL_LENGTH - 1);
    begin_frame(epoch);
    compile = sts2_trace_shader_v1.begin();
    stop_epoch(epoch);
    sts2_trace_shader_v1.end(compile, 0, NULL, describe_shader);
    assert(shader_descriptions == 4 && !finish_frame(epoch));
}

static int descriptions;
static int describe_node(uint64_t id, uint16_t *out, int capacity) {
    descriptions++;
    if (!id) return 0; // freed during callback
    if (id == 1) {
        out[capacity - 1] = 0xd83d;
        return capacity;
    }
    assert(id == 2);
    memcpy(out, TEXT("战斗.cs") * 2);
    return 5;
}

static void tree_callbacks(void) {
    uint64_t epoch = start_epoch();
    assert(!sts2_trace_tree_v1.active());
    begin_frame(epoch);
    assert(sts2_trace_tree_v1.active());
    uint64_t root = sts2_trace_native_v1.begin();
    tick += 2;
    uint64_t ready = sts2_trace_tree_v1.begin();
    tick += 3;
    uint64_t callback = sts2_trace_tree_v1.begin();
    tick += 4;
    uint64_t nested = sts2_trace_native_v1.begin();
    tick += 10;
    sts2_trace_native_v1.end(nested, "sts2.enter_tree");
    sts2_trace_tree_v1.end(callback, TEXT("engine.tree_script_ready"), 1, describe_node);
    assert(trace.phases[1].label.detail_length == DETAIL_LENGTH - 1);
    callback = sts2_trace_tree_v1.begin();
    tick += 6;
    sts2_trace_tree_v1.end(callback, TEXT("engine.tree_script_ready"), 2, describe_node);
    callback = sts2_trace_tree_v1.begin();
    tick += 1;
    sts2_trace_tree_v1.end(callback, TEXT("engine.tree_script_ready"), 3, describe_node);
    sts2_trace_tree_v1.end(ready, TEXT("engine.tree_ready"), 0, describe_node);
    sts2_trace_native_v1.end(root, "sts2.enter_tree");
    const Trace *frame = finish_frame(epoch);
    assert(frame->size == 3 && !frame->dropped && descriptions == 3);
    assert(frame->phases[0].total_ns == 12 && frame->phases[0].count == 2);
    const Phase *script = &frame->phases[1];
    assert(script->total_ns == 11 && script->count == 3 && script->slowest_ns == 6);
    assert(script->label.detail_length == 5 && !memcmp(script->label.detail, TEXT("战斗.cs") * 2));
    assert(frame->phases[2].total_ns == 3 && !frame->phases[2].label.detail_length);
    stop_epoch(epoch);
}

static void slow_messages(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    uint64_t flush = sts2_trace_begin_v1();
    uint64_t msg = sts2_trace_begin_v1();
    uint64_t jit = sts2_trace_begin_v1();
    tick += 500000;
    end_native(jit, "mono.jit");
    tick += 2500000;
    assert(!sts2_trace_message_v1(msg, NULL, 0)); // exactly 3 ms stays in the flush
    for (int i = 0; i < 3; i++) {
        msg = sts2_trace_begin_v1();
        jit = sts2_trace_begin_v1();
        tick += 1000000;
        end_native(jit, "mono.jit");
        tick += 2000001 + i;
        assert(sts2_trace_message_v1(msg, NULL, 0));
        if (i == 1) sts2_trace_message_v1(msg, TEXT("标签::排版"));
        else sts2_trace_message_v1(msg, TEXT("NoiseTexture2D::_update_texture"));
    }
    end_native(flush, "sts2.messages");
    const Trace *frame = finish_frame(epoch);
    assert(frame->size == 4 && !frame->dropped);
    assert(frame->phases[0].total_ns == 3500000);
    assert(frame->phases[1].count == 2 && frame->phases[1].total_ns == 4000004 && frame->phases[1].slowest_ns == 2000003);
    assert(!memcmp(frame->phases[2].label.detail, TEXT("标签::排版") * 2));
    assert(frame->phases[3].total_ns == 2500000);
    stop_epoch(epoch);
}

static void draw_boundaries(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    tick = 310;
    sts2_trace_context_v1(TEXT("room"), TEXT("combat"));
    tick = 320;
    sts2_trace_draw_v1(101, 3, 1000, 7, 2, 1, 3, 0, TEXT("SLIMES"), TEXT("NCombatRoom"), NULL, 0);
    pthread_t worker;
    assert(!pthread_create(&worker, NULL, background, NULL));
    assert(!pthread_join(worker, NULL));
    const Trace *frame = finish_frame(epoch);
    assert(frame && frame->draws == 1 && frame->mask == 3 && frame->progress == 1000 && frame->mask_flags == 7);
    assert(frame->process_frame == 101 && frame->draw_ns == 320 && frame->context_ns == 310);
    assert(frame->floor == 2 && frame->round == 1 && frame->game_flags == 3 && frame->act == 0);
    assert(frame->location[0].detail_length == 6 && !memcmp(frame->location[0].detail, TEXT("SLIMES") * 2));
    assert(frame->location_dirty && frame->context_dirty);
    trace.location_dirty = trace.context_dirty = false; // delivered to the JNI scratch arrays
    begin_frame(epoch);
    sts2_trace_draw_v1(102, 2, 400, 7, 2, 1, 3, 0, TEXT("SLIMES"), TEXT("NCombatRoom"), NULL, 0);
    assert(!trace.location_dirty && !trace.context_dirty);
    begin_frame(epoch); // no swap, then a Vulkan step without a draw
    frame = finish_frame(epoch);
    assert(frame && !frame->draws);
    begin_frame(epoch);
    sts2_trace_draw_v1(104, 1, 0, 0, 2, 2, 7, 0, TEXT("SLIMES"), TEXT("NCombatRoom"), TEXT("STRIKE"));
    assert(trace.location_dirty && trace.location[2].detail_length == 6);
    sts2_trace_draw_v1(104, 1, 0, 0, 2, 2, 7, 0, TEXT("SLIMES"), TEXT("NCombatRoom"), NULL, 0);
    frame = finish_frame(epoch);
    assert(frame && frame->draws == 2 && !frame->location[2].detail_length);
    stop_epoch(epoch);
    epoch = start_epoch();
    begin_frame(epoch);
    frame = finish_frame(epoch);
    assert(frame && !frame->draws && !frame->context_ns && frame->context_dirty && frame->location_dirty);
    stop_epoch(epoch);
}

static void bounds(void) {
    uint64_t epoch = start_epoch();
    begin_frame(epoch);
    uint16_t detail[DETAIL_LENGTH + 1] = {0};
    detail[DETAIL_LENGTH - 1] = 0xd83d;
    detail[DETAIL_LENGTH] = 0xde00;
    for (uint16_t name = 1; name <= MAX_PHASES + 1; name++) {
        uint64_t scope = sts2_trace_begin_v1();
        tick++;
        sts2_trace_end_v1(scope, &name, 1, detail, DETAIL_LENGTH + 1);
    }
    const Trace *frame = finish_frame(epoch);
    assert(frame && frame->size == MAX_PHASES && frame->dropped == 1);
    assert(frame->phases[0].label.detail_length == DETAIL_LENGTH - 1);

    begin_frame(epoch);
    uint64_t scopes[MAX_DEPTH + 1];
    for (int i = 0; i <= MAX_DEPTH; i++) {
        scopes[i] = sts2_trace_begin_v1();
        tick++;
    }
    assert(!sts2_trace_begin_v1());
    tick += 100; // excess depth must not inflate the last accepted parent
    for (int i = MAX_DEPTH; i >= 0; i--) sts2_trace_end_v1(scopes[i], TEXT("nested"), NULL, 0);
    frame = finish_frame(epoch);
    assert(frame && frame->size == 1 && frame->dropped == 2);
    assert(frame->phases[0].count == MAX_DEPTH && frame->phases[0].total_ns == MAX_DEPTH);
    assert(!frame->phases[0].label.detail_length);
    begin_frame(epoch);
    sts2_trace_context_v1(TEXT("room"), TEXT("shop"));
    sts2_trace_context_v1(NULL, 0, NULL, 0);
    assert(sts2_trace_begin_v1());
    frame = finish_frame(epoch);
    assert(frame && !frame->size && !frame->context.phase_length && frame->dropped == 1);
    stop_epoch(epoch);
}

int main(void) {
    nesting_and_lifecycle();
    native_within_managed();
    jit_evidence();
    shader_evidence();
    allocation_and_gc_evidence();
    tree_callbacks();
    slow_messages();
    draw_boundaries();
    bounds();
    return 0;
}
