#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// Java owns foreground epochs. Only the thread executing begin_frame can
// record scopes, and a stop on another thread immediately invalidates them.
enum { MAX_PHASES = 40, MAX_DEPTH = 32, PHASE_LENGTH = 64, DETAIL_LENGTH = 192 };
// PerformanceRecorder.MemoryProbe: counters, followed by packed pause records.
enum { COUNTERS = 10, MAX_GC = 8, GC_WIDTH = 7, REASON_BYTES = 64 };

typedef struct {
    uint16_t phase[PHASE_LENGTH], detail[DETAIL_LENGTH];
    int phase_length, detail_length;
} Label;

typedef struct {
    Label label;
    int64_t total_ns, count, slowest_ns, slowest_start_ns, slowest_wall_ns;
} Phase;

typedef struct {
    uint64_t token;
    int64_t start_ns, children_ns;
} Scope;

typedef struct {
    uint64_t epoch, sequence;
    bool open;
    Label context;
    int64_t context_ns;
    // Last labels delivered to the render thread's reusable JNI arrays. Changes
    // survive abandoned frames until the next finish; draw data itself never does.
    bool context_dirty, location_dirty;
    Label location[3]; // room, screen, action (detail buffers)
    int draws, mask, progress, mask_flags, floor, round, game_flags, act;
    int64_t process_frame, draw_ns;
    int64_t counters[COUNTERS];
    int gc_count;
    int64_t gc[MAX_GC * GC_WIDTH];
    char reasons[MAX_GC * REASON_BYTES];
    int size, depth, dropped;
    Phase phases[MAX_PHASES];
    Scope stack[MAX_DEPTH + 1]; // extra slot excludes overflow from its parent's time
} Trace;

static _Atomic uint64_t epoch_counter, active_epoch;
static _Thread_local Trace trace;

static uint64_t start_epoch(void) {
    uint64_t epoch = atomic_fetch_add(&epoch_counter, 1) + 1;
    atomic_store(&active_epoch, epoch);
    return epoch;
}

static void stop_epoch(uint64_t epoch) {
    atomic_compare_exchange_strong(&active_epoch, &epoch, 0);
}

static void begin_frame(uint64_t epoch) {
    if (epoch != atomic_load(&active_epoch)) return;
    if (trace.epoch != epoch) {
        trace.context.phase_length = trace.context.detail_length = 0;
        trace.context_ns = 0;
        trace.context_dirty = trace.location_dirty = true;
    }
    trace.draws = 0;
    trace.counters[0] = -1;
    trace.counters[4] = -1;
    trace.counters[8] = trace.counters[9] = -1;
    trace.gc_count = 0;
    trace.epoch = epoch;
    trace.open = true;
    // Also discards an abandoned draw that never reached EGL swap.
    trace.size = trace.depth = trace.dropped = 0;
}

static const Trace *finish_frame(uint64_t epoch) {
    if (!trace.open || trace.epoch != epoch) return NULL;
    trace.open = false;
    trace.dropped += trace.depth;
    return epoch == atomic_load(&active_epoch) ? &trace : NULL;
}

static void set_detail(Label *label, const uint16_t *detail, int length) {
    if (length > DETAIL_LENGTH) {
        length = DETAIL_LENGTH;
        // Don't split a UTF-16 surrogate pair at the truncation boundary.
        if ((detail[length - 1] & 0xfc00) == 0xd800) length--;
    }
    label->detail_length = length;
    if (length) memcpy(label->detail, detail, length * sizeof(*detail));
}

int sts2_trace_active_v1(void) {
    uint64_t epoch = atomic_load(&active_epoch);
    return epoch && trace.open && trace.epoch == epoch;
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts); // SystemClock.elapsedRealtimeNanos
    return (int64_t) ts.tv_sec * 1000000000 + ts.tv_nsec;
}

// Independent of the draw ABI. Multiple pre-draws within a swap keep the last
// snapshot, just like draw_ns. The recorder differences successful samples.
__attribute__((visibility("default"))) void sts2_trace_alloc_v1(int64_t thread_bytes, int64_t total_bytes,
        int gen0, int gen1) {
    if (!sts2_trace_active_v1()) return;
    trace.counters[0] = thread_bytes;
    trace.counters[1] = total_bytes;
    trace.counters[2] = gen0;
    trace.counters[3] = gen1;
}

// Cumulative pre-draw snapshots. Never charge overlapping GC/JIT to exclusive phases.
__attribute__((visibility("default"))) void sts2_trace_coreclr_v1(int64_t jit_ns, int64_t methods,
        int64_t pause_ns, int gen2) {
    if (!sts2_trace_active_v1()) return;
    trace.counters[4] = jit_ns;
    trace.counters[5] = methods;
    trace.counters[6] = pause_ns;
    trace.counters[7] = gen2;
}

// Independent of the slow-frame threshold: the visible and input-ready markers
// can coincide or land on different draws. Neither is a CPU phase.
__attribute__((visibility("default"))) void sts2_trace_selection_v1(int64_t visible_us, int64_t interactive_us) {
    if (!sts2_trace_active_v1()) return;
    if (visible_us >= 0) trace.counters[8] = visible_us;
    if (interactive_us >= 0) trace.counters[9] = interactive_us;
}

// Mono calls after restart_world, before ending the existing mono.gc_* scope.
// Keep this evidence separate from exclusive phase times to avoid double-counting.
__attribute__((visibility("default"))) void sts2_trace_gc_v1(int generation, int stage, int cycle,
        const char *reason, uint64_t before, uint64_t after) {
    if (!sts2_trace_active_v1()) return;
    int index = trace.gc_count++;
    if (index >= MAX_GC) return;
    int64_t *event = trace.gc + index * GC_WIDTH;
    event[0] = trace.depth ? trace.stack[trace.depth - 1].start_ns : -1;
    event[1] = now_ns();
    event[2] = generation;
    event[3] = stage;
    event[4] = cycle;
    event[5] = before;
    event[6] = after;
    // ASCII SGen reason; don't retain a Mono pointer beyond the callback.
    char *text = trace.reasons + index * REASON_BYTES;
    strncpy(text, reason ? reason : "", REASON_BYTES - 1);
    text[REASON_BYTES - 1] = '\0';
}

void sts2_trace_context_v1(const uint16_t *phase, int length, const uint16_t *detail, int detail_length) {
    if (!sts2_trace_active_v1()) return;
    trace.context_dirty = true;
    trace.context_ns = now_ns();
    Label *context = &trace.context;
    context->phase_length = length <= PHASE_LENGTH ? length : 0;
    if (!context->phase_length) {
        context->detail_length = 0;
        return;
    }
    memcpy(context->phase, phase, length * sizeof(*phase));
    set_detail(context, detail, detail_length);
}

static void update_location(Label *label, const uint16_t *text, int length) {
    if (label->detail_length == length && (!length || !memcmp(label->detail, text, length * sizeof(*text)))) return;
    set_detail(label, text, length);
    trace.location_dirty = true;
}

// Optional managed ABI, independent of the engine/Mono scope ABI.
void sts2_trace_draw_v1(int64_t process_frame, int mask, int progress, int mask_flags,
        int floor, int round, int game_flags, int act, const uint16_t *room, int room_length,
        const uint16_t *screen, int screen_length, const uint16_t *action, int action_length) {
    if (!sts2_trace_active_v1()) return;
    trace.draws++;
    trace.draw_ns = now_ns();
    trace.process_frame = process_frame;
    trace.mask = mask;
    trace.progress = progress;
    trace.mask_flags = mask_flags;
    trace.floor = floor;
    trace.round = round;
    trace.game_flags = game_flags;
    trace.act = act;
    update_location(&trace.location[0], room, room_length);
    update_location(&trace.location[1], screen, screen_length);
    update_location(&trace.location[2], action, action_length);
}

uint64_t sts2_trace_begin_v1(void) {
    if (!sts2_trace_active_v1()) return 0;
    if (trace.depth > MAX_DEPTH) {
        trace.dropped++;
        return 0;
    }
    Scope *scope = &trace.stack[trace.depth++];
    scope->token = ++trace.sequence;
    scope->children_ns = 0;
    scope->start_ns = now_ns();
    return scope->token;
}

static Phase *find_phase(const uint16_t *name, int length, const uint16_t *key, int key_length) {
    if (!length || length > PHASE_LENGTH) return NULL;
    size_t bytes = length * sizeof(*name);
    for (int i = 0; i < trace.size; i++) {
        Phase *phase = &trace.phases[i];
        if (phase->label.phase_length == length && !memcmp(phase->label.phase, name, bytes) &&
            (!key || (phase->label.detail_length == key_length && !memcmp(phase->label.detail, key, key_length * sizeof(*key))))) return phase;
    }
    if (trace.size == MAX_PHASES) return NULL;
    Phase *phase = &trace.phases[trace.size++];
    phase->label.phase_length = length;
    memcpy(phase->label.phase, name, bytes);
    phase->count = phase->total_ns = phase->slowest_ns = 0;
    return phase;
}

// Only a new exclusive maximum needs a label. Tree callbacks can run thousands
// of times in a frame; don't resolve a node or format its script path each time.
static Phase *finish_scope(uint64_t token, const uint16_t *name, int length) {
    if (!sts2_trace_active_v1() || !trace.depth) return NULL;
    Scope *scope = &trace.stack[trace.depth - 1];
    if (scope->token != token) return NULL; // stale scope from an abandoned frame
    int64_t elapsed = now_ns() - scope->start_ns;
    if (--trace.depth) trace.stack[trace.depth - 1].children_ns += elapsed;
    Phase *phase = trace.depth < MAX_DEPTH ? find_phase(name, length, NULL, 0) : NULL;
    if (!phase) {
        trace.dropped++;
        return NULL;
    }
    int64_t exclusive = elapsed - scope->children_ns;
    phase->total_ns += exclusive;
    if (phase->count++ && exclusive <= phase->slowest_ns) return NULL;
    phase->slowest_ns = exclusive;
    phase->slowest_start_ns = scope->start_ns;
    phase->slowest_wall_ns = elapsed;
    return phase;
}

void sts2_trace_end_v1(uint64_t token, const uint16_t *name, int length, const uint16_t *detail, int detail_length) {
    Phase *phase = finish_scope(token, name, length);
    if (phase) set_detail(&phase->label, detail, detail_length);
}

typedef int (*TreeDetail)(uint64_t, uint16_t *, int);

static void end_tree(uint64_t token, const uint16_t *name, int length, uint64_t id, TreeDetail describe) {
    Phase *phase = finish_scope(token, name, length);
    if (!phase) return;
    Label *label = &phase->label;
    int n = describe(id, label->detail, DETAIL_LENGTH);
    if (n && (label->detail[n - 1] & 0xfc00) == 0xd800) n--;
    label->detail_length = n;
}

// jit-trace.patch: the compiler lends these fields only while ending a new
// exclusive maximum. Never retain the compile context or any metadata pointer.
typedef struct Sts2JitInfo {
    const char *assembly, *type, *method;
    int64_t il_bytes;
    uint32_t token;
    uint8_t generic, inflated, generic_class, shared, wrapper, dynamic, failed;
} Sts2JitInfo;

typedef void (*JitDescribe)(const void *, Sts2JitInfo *);

static int64_t jit_elapsed(uint64_t token) {
    if (!sts2_trace_active_v1() || !trace.depth || trace.depth > MAX_DEPTH) return -1;
    const Scope *scope = &trace.stack[trace.depth - 1];
    if (scope->token != token) return -1;
    return now_ns() - scope->start_ns - scope->children_ns;
}

// Write directly into the existing UTF-16 label, without stdio/locale locks.
static void jit_char(Label *label, uint16_t c) {
    if (label->detail_length < DETAIL_LENGTH) label->detail[label->detail_length++] = c;
}

static void jit_name(Label *label, const char *name, int limit) {
    if (!name || !*name) name = "?";
    for (int i = 0; i < limit && name[i]; i++) {
        unsigned char c = name[i];
        if (i == limit - 1 && name[i + 1]) c = '~';
        jit_char(label, c > ' ' && c < 127 && c != '!' && c != ':' ? c : '?');
    }
}

static void jit_number(Label *label, const char *prefix, int64_t value) {
    while (*prefix) jit_char(label, *prefix++);
    if (value < 0) {
        jit_char(label, '?');
        return;
    }
    int first = label->detail_length;
    do {
        jit_char(label, '0' + value % 10);
        value /= 10;
    } while (value);
    for (int last = label->detail_length - 1; first < last; first++, last--) {
        uint16_t c = label->detail[first];
        label->detail[first] = label->detail[last];
        label->detail[last] = c;
    }
}

static void end_jit(uint64_t token, int64_t ir_ns, int64_t opt_ns, const void *cfg, JitDescribe describe) {
    static const uint16_t name[] = u"mono.jit";
    Phase *phase = finish_scope(token, name, sizeof(name) / sizeof(*name) - 1);
    if (!phase) return;
    Sts2JitInfo info;
    describe(cfg, &info);
    Label *label = &phase->label;
    label->detail_length = 0;
    jit_char(label, '0');
    jit_char(label, 'x');
    for (int shift = 28; shift >= 0; shift -= 4) jit_char(label, "0123456789abcdef"[(info.token >> shift) & 15]);
    jit_char(label, ' ');
    int flags = label->detail_length;
    if (info.generic) jit_char(label, 'G');
    if (info.inflated) jit_char(label, 'I');
    if (info.generic_class) jit_char(label, 'C');
    if (info.shared) jit_char(label, 'S');
    if (info.dynamic) jit_char(label, 'D');
    if (info.failed) jit_char(label, 'E');
    if (flags == label->detail_length) jit_char(label, '-');
    jit_number(label, " w=", info.wrapper);
    jit_number(label, " il=", info.il_bytes);
    // Exclusive microseconds through IR, optimization, and backend. A failed
    // compile charges its last partial stage, leaving unreached stages unknown.
    int64_t total = phase->slowest_ns;
    jit_number(label, " us=", (ir_ns < 0 ? total : ir_ns) / 1000);
    jit_number(label, "/", ir_ns < 0 ? -1 : ((opt_ns < 0 ? total : opt_ns) - ir_ns) / 1000);
    jit_number(label, "/", opt_ns < 0 ? -1 : (total - opt_ns) / 1000);
    jit_char(label, ' ');
    jit_name(label, info.assembly, 32);
    jit_char(label, '!');
    jit_name(label, info.type, 48);
    jit_char(label, ':');
    jit_char(label, ':');
    jit_name(label, info.method, DETAIL_LENGTH - label->detail_length);
}

__attribute__((visibility("default"))) const struct {
    int64_t (*elapsed)(uint64_t);
    void (*end)(uint64_t, int64_t, int64_t, const void *, JitDescribe);
} sts2_trace_jit_v1 = { jit_elapsed, end_jit };

// The GLES scope owns its version and resource hints. Borrow them only for
// the slowest exclusive sample, never across a callback or a frame boundary.
typedef int (*ShaderDetail)(const void *, uint16_t *, int);

static void end_shader(uint64_t token, int binary, const void *scope, ShaderDetail describe) {
    static const uint16_t compile_name[] = u"engine.shader_compile";
    static const uint16_t binary_name[] = u"engine.shader_binary";
    Phase *phase = binary ? finish_scope(token, binary_name, sizeof(binary_name) / sizeof(*binary_name) - 1)
                          : finish_scope(token, compile_name, sizeof(compile_name) / sizeof(*compile_name) - 1);
    if (!phase) return;
    Label *label = &phase->label;
    int n = describe(scope, label->detail, DETAIL_LENGTH);
    if (n && (label->detail[n - 1] & 0xfc00) == 0xd800) n--;
    label->detail_length = n;
}

__attribute__((visibility("default"))) const struct {
    uint64_t (*begin)(void);
    void (*end)(uint64_t, int, const void *, ShaderDetail);
} sts2_trace_shader_v1 = { sts2_trace_begin_v1, end_shader };

// Optional, independent of sts2_trace_native_v1. The engine checks the frame
// once per _set_tree and never retains a Node pointer across a notification.
__attribute__((visibility("default"))) const struct {
    int (*active)(void);
    uint64_t (*begin)(void);
    void (*end)(uint64_t, const uint16_t *, int, uint64_t, TreeDetail);
} sts2_trace_tree_v1 = { sts2_trace_active_v1, sts2_trace_begin_v1, end_tree };

// Godot and Mono resolve this pair once, before running any probes. Begin is
// the same thread/epoch gate as for managed scopes, including on GC workers.
// Keep Perfetto's existing short names; the recording uses its own namespace.
static void end_native(uint64_t token, const char *name) {
    uint16_t text[PHASE_LENGTH];
    int length = 0;
    if (!strncmp(name, "sts2.", 5)) {
        memcpy(text, u"engine.", 7 * sizeof(*text));
        length = 7;
        name += 5;
        if (!strcmp(name, "messages")) name = "message_queue";
        else if (!strcmp(name, "text")) name = "label_layout";
    }
    while (*name && length < PHASE_LENGTH) text[length++] = (unsigned char)*name++;
    sts2_trace_end_v1(token, text, length, NULL, 0);
}

// First call completes a short dispatch or requests a name. A short dispatch
// belongs to the parent flush, except for any probes nested inside it. Slow
// calls are grouped by receiver/method and never counted twice in the flush.
__attribute__((visibility("default"))) int sts2_trace_message_v1(uint64_t token, const uint16_t *detail, int length) {
    if (!sts2_trace_active_v1() || trace.depth < 2) return 0;
    Scope *scope = &trace.stack[trace.depth - 1];
    if (scope->token != token) return 0;
    int64_t elapsed = now_ns() - scope->start_ns;
    if (!detail && elapsed > 3000000 && trace.depth <= MAX_DEPTH) return 1;
    Scope *parent = &trace.stack[--trace.depth - 1];
    if (!detail) {
        parent->children_ns += scope->children_ns;
        return 0;
    }
    if (length > DETAIL_LENGTH) {
        length = DETAIL_LENGTH;
        if ((detail[length - 1] & 0xfc00) == 0xd800) length--;
    }
    static const uint16_t name[] = u"engine.message";
    Phase *phase = find_phase(name, sizeof(name) / sizeof(*name) - 1, detail, length);
    if (!phase) {
        parent->children_ns += scope->children_ns;
        trace.dropped++;
        return 0;
    }
    parent->children_ns += elapsed;
    int64_t exclusive = elapsed - scope->children_ns;
    phase->total_ns += exclusive;
    if (!phase->count++ || exclusive > phase->slowest_ns) {
        phase->slowest_ns = exclusive;
        phase->slowest_start_ns = scope->start_ns;
        phase->slowest_wall_ns = elapsed;
        set_detail(&phase->label, detail, length);
    }
    return 0;
}

__attribute__((visibility("default"))) const struct {
    uint64_t (*begin)(void);
    void (*end)(uint64_t, const char *);
} sts2_trace_native_v1 = { sts2_trace_begin_v1, end_native };

#ifdef __ANDROID__
#include <jni.h>

JNIEXPORT jlong JNICALL Java_com_godot_game_PerformanceRecorder_nativeStart(JNIEnv *env, jclass cls) {
    return (jlong) start_epoch();
}

JNIEXPORT void JNICALL Java_com_godot_game_PerformanceRecorder_nativeStop(JNIEnv *env, jclass cls, jlong epoch) {
    stop_epoch(epoch);
}

JNIEXPORT void JNICALL Java_com_godot_game_PerformanceRecorder_nativeBeginFrame(JNIEnv *env, jclass cls, jlong epoch) {
    begin_frame(epoch);
}

// Optional side channel, read before nativeFinishFrame closes the frame. Old
// launchers keep their JNI layout; the writer decodes strings off-thread.
JNIEXPORT jint JNICALL Java_com_godot_game_PerformanceRecorder_nativeReadMemory(
        JNIEnv *env, jclass cls, jlong epoch, jlongArray metrics, jbyteArray reasons) {
    if (!sts2_trace_active_v1() || trace.epoch != (uint64_t) epoch) return 0;
    if (trace.counters[0] >= 0) (*env)->SetLongArrayRegion(env, metrics, 0, COUNTERS, trace.counters);
    if (trace.gc_count) {
        int count = trace.gc_count < MAX_GC ? trace.gc_count : MAX_GC;
        (*env)->SetLongArrayRegion(env, metrics, COUNTERS, count * GC_WIDTH, trace.gc);
        (*env)->SetByteArrayRegion(env, reasons, 0, count * REASON_BYTES, (const jbyte *)trace.reasons);
    }
    return trace.gc_count;
}

static bool put_string(JNIEnv *env, jobjectArray labels, int index, const uint16_t *text, int length) {
    if (!length) {
        (*env)->SetObjectArrayElement(env, labels, index, NULL);
        return !(*env)->ExceptionCheck(env);
    }
    jstring value = (*env)->NewString(env, text, length);
    if (!value) return false;
    (*env)->SetObjectArrayElement(env, labels, index, value);
    (*env)->DeleteLocalRef(env, value);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jint JNICALL Java_com_godot_game_PerformanceRecorder_nativeFinishFrame(
        JNIEnv *env, jclass cls, jlong epoch, jobjectArray names, jlongArray draw,
        jobjectArray labels, jlongArray values) {
    const Trace *frame = finish_frame(epoch);
    if (!frame || !draw) return 0;
    // FrameState: reuse the same arrays even on slow frames. No Java string
    // construction on steady-state draws. A missing pre-draw is not a clear frame.
    jlong state[] = { frame->draws, frame->mask, frame->progress, frame->mask_flags,
        frame->floor, frame->round, frame->game_flags, frame->act, frame->context_ns, frame->process_frame, frame->draw_ns };
    (*env)->SetLongArrayRegion(env, draw, 0, sizeof(state) / sizeof(state[0]), state);
    if (frame->context_dirty) {
        const Label *label = &frame->context;
        if (!put_string(env, names, 0, label->phase, label->phase_length) ||
            !put_string(env, names, 1, label->detail, label->detail_length)) return 0;
        trace.context_dirty = false;
    }
    if (frame->draws && frame->location_dirty) {
        for (int i = 0; i < 3; i++) {
            const Label *label = &frame->location[i];
            if (!put_string(env, names, i + 2, label->detail, label->detail_length)) return 0;
        }
        trace.location_dirty = false;
    }
    if (!labels) return 0;
    // Evidence: context pair followed by phase/detail pairs. Each phase
    // has exclusive/count/slowest exclusive, then slowest start and wall time.
    jlong metrics[1 + 5 * MAX_PHASES];
    metrics[0] = frame->dropped;
    for (int i = 0; i <= frame->size; i++) {
        const Label *label = &frame->context;
        if (i) {
            const Phase *phase = &frame->phases[i - 1];
            label = &phase->label;
            metrics[5 * i - 4] = phase->total_ns;
            metrics[5 * i - 3] = phase->count;
            metrics[5 * i - 2] = phase->slowest_ns;
            metrics[5 * i - 1] = phase->slowest_start_ns;
            metrics[5 * i] = phase->slowest_wall_ns;
        }
        if (label->phase_length &&
            (!put_string(env, labels, 2 * i, label->phase, label->phase_length) ||
             !put_string(env, labels, 2 * i + 1, label->detail, label->detail_length))) return 0;
    }
    (*env)->SetLongArrayRegion(env, values, 0, 1 + 5 * frame->size, metrics);
    return frame->size;
}
#endif
