#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// Java owns foreground epochs. Only the thread executing begin_frame can
// record scopes, and a stop on another thread immediately invalidates them.
enum { MAX_PHASES = 40, MAX_DEPTH = 32, PHASE_LENGTH = 64, DETAIL_LENGTH = 192 };

typedef struct {
    uint16_t phase[PHASE_LENGTH], detail[DETAIL_LENGTH];
    int phase_length, detail_length;
} Label;

typedef struct {
    Label label;
    int64_t total_ns, count, slowest_ns;
} Phase;

typedef struct {
    uint64_t token;
    int64_t start_ns, children_ns;
} Scope;

typedef struct {
    uint64_t epoch, sequence;
    bool open;
    Label context;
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
    if (trace.epoch != epoch) trace.context.phase_length = 0;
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

void sts2_trace_context_v1(const uint16_t *phase, int length, const uint16_t *detail, int detail_length) {
    if (!sts2_trace_active_v1()) return;
    Label *context = &trace.context;
    context->phase_length = length <= PHASE_LENGTH ? length : 0;
    if (!context->phase_length) return;
    memcpy(context->phase, phase, length * sizeof(*phase));
    set_detail(context, detail, detail_length);
}

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts); // SystemClock.elapsedRealtimeNanos
    return (int64_t) ts.tv_sec * 1000000000 + ts.tv_nsec;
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

void sts2_trace_end_v1(uint64_t token, const uint16_t *name, int length, const uint16_t *detail, int detail_length) {
    if (!sts2_trace_active_v1() || !trace.depth) return;
    Scope *scope = &trace.stack[trace.depth - 1];
    if (scope->token != token) return; // stale scope from an abandoned frame
    int64_t elapsed = now_ns() - scope->start_ns;
    if (--trace.depth) trace.stack[trace.depth - 1].children_ns += elapsed;
    Phase *phase = trace.depth < MAX_DEPTH ? find_phase(name, length, NULL, 0) : NULL;
    if (!phase) {
        trace.dropped++;
        return;
    }
    int64_t exclusive = elapsed - scope->children_ns;
    phase->total_ns += exclusive;
    if (!phase->count++ || exclusive > phase->slowest_ns) {
        phase->slowest_ns = exclusive;
        set_detail(&phase->label, detail, detail_length);
    }
}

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

static bool put_string(JNIEnv *env, jobjectArray labels, int index, const uint16_t *text, int length) {
    if (!length) return true;
    jstring value = (*env)->NewString(env, text, length);
    if (!value) return false;
    (*env)->SetObjectArrayElement(env, labels, index, value);
    (*env)->DeleteLocalRef(env, value);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jint JNICALL Java_com_godot_game_PerformanceRecorder_nativeFinishFrame(
        JNIEnv *env, jclass cls, jlong epoch, jobjectArray labels, jlongArray values) {
    const Trace *frame = finish_frame(epoch);
    if (!frame || !labels) return 0; // normal frames never cross the bridge with a payload
    // PerformanceRecorder.Evidence: context pair, then one label pair and
    // one (exclusive ns, count, slowest ns) triple per phase.
    jlong metrics[1 + 3 * MAX_PHASES];
    metrics[0] = frame->dropped;
    for (int i = 0; i <= frame->size; i++) {
        const Label *label = &frame->context;
        if (i) {
            const Phase *phase = &frame->phases[i - 1];
            label = &phase->label;
            metrics[3 * i - 2] = phase->total_ns;
            metrics[3 * i - 1] = phase->count;
            metrics[3 * i] = phase->slowest_ns;
        }
        if (label->phase_length &&
            (!put_string(env, labels, 2 * i, label->phase, label->phase_length) ||
             !put_string(env, labels, 2 * i + 1, label->detail, label->detail_length))) return 0;
    }
    (*env)->SetLongArrayRegion(env, values, 0, 1 + 3 * frame->size, metrics);
    return frame->size;
}
#endif
