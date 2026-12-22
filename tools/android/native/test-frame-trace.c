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
    bounds();
    return 0;
}
