#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// Java owns foreground epochs. Only the thread executing begin_frame can
// record scopes, and a stop on another thread immediately invalidates them.
enum { MAX_PHASES = 16, MAX_DEPTH = 16, PHASE_LENGTH = 64, DETAIL_LENGTH = 192 };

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

static Phase *find_phase(const uint16_t *name, int length) {
    if (!length || length > PHASE_LENGTH) return NULL;
    size_t bytes = length * sizeof(*name);
    for (int i = 0; i < trace.size; i++) {
        Phase *phase = &trace.phases[i];
        if (phase->label.phase_length == length && !memcmp(phase->label.phase, name, bytes)) return phase;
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
    Phase *phase = trace.depth < MAX_DEPTH ? find_phase(name, length) : NULL;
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
