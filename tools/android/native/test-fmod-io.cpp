// Build with -std=c++17 -pthread and the pinned FMOD 2.03.06 public headers.
// Real file, real file runner, no timing assumptions. Run under timeout for deadlocks.
#include "fmod-io.h"
#include <cassert>
#include <cstdio>
#include <functional>
#include <memory>
#include <thread>

static_assert(FMOD_VERSION == 0x00020306);

class Signal {
    std::mutex mutex;
    std::condition_variable cv;
    unsigned count = 0;
public:
    void post() {
        std::lock_guard<std::mutex> lock(mutex);
        ++count;
        cv.notify_all();
    }
    void wait(unsigned n = 1) {
        std::unique_lock<std::mutex> lock(mutex);
        cv.wait(lock, [&] { return count >= n; });
    }
};

struct Gate {
    Signal entered, resume;
    void stop() { entered.post(); resume.wait(); }
};

// Observe the real predicate under the queue lock so a cancel can't pass the
// test merely because its thread hasn't been scheduled yet.
struct ObservedSignal : std::condition_variable {
    static inline thread_local Signal *waiting = nullptr;
    static inline thread_local bool once = false;

    template <typename Ready>
    void wait(std::unique_lock<std::mutex> &lock, Ready ready) {
        std::condition_variable::wait(lock, [&] {
            if (ready()) return true;
            if (waiting) waiting->post();
            if (once) waiting = nullptr;
            return false;
        });
    }
};

struct Input {
    FILE *fp;
    Gate *reading = nullptr;
    int direct = 0, buffered = 0;
    explicit Input(FILE *file) : fp(file) { assert(fp); }
    ~Input() { std::fclose(fp); }
    int get_error() const { return std::ferror(fp); }
    long get_length() {
        assert(!std::fseek(fp, 0, SEEK_END));
        return std::ftell(fp);
    }
    void seek(unsigned pos) { assert(!std::fseek(fp, pos, SEEK_SET)); }
    size_t get_buffer(uint8_t *dst, size_t count) {
        ++direct;
        if (reading) reading->stop();
        return std::fread(dst, 1, count, fp);
    }
    struct Bytes {
        uint8_t bytes[3];
        size_t used;
        size_t size() const { return used; }
        const uint8_t *ptr() const { return bytes; }
    };
    Bytes get_buffer(size_t count) {
        ++buffered;
        Bytes b{};
        assert(count <= sizeof(b.bytes));
        b.used = std::fread(b.bytes, 1, count, fp);
        return b;
    }
};

struct Ref {
    std::shared_ptr<Input> file;
    bool is_valid() const { return file != nullptr; }
    Input *ptr() const { return file.get(); }
    Input *operator->() const { return file.get(); }
};
using Runner = Sts2Audio::FileRunner<Ref, ObservedSignal>;

static void check_failed_open() {
    auto bad = std::make_shared<Input>(std::fopen("/dev/null", "r"));
    assert(std::fputc('x', bad->fp) == EOF && bad->get_error());
    for (auto file : {Ref{}, Ref{bad}}) {
        unsigned size = 7;
        void *handle = &size;
        assert(Runner::open("res://banks/desktop/missing.bank", &size, &handle, file, 0) == FMOD_ERR_FILE_NOTFOUND);
        assert(!handle && !size && Runner::close(handle) == FMOD_OK);
    }
}

static void *open_file(Ref file = {std::make_shared<Input>(std::tmpfile())}) {
    assert(std::fwrite("abcdef", 1, 6, file->fp) == 6);
    unsigned size;
    void *handle;
    assert(Runner::open("res://banks/desktop/file.bank", &size, &handle, file, 0) == FMOD_OK);
    assert(size == 6 && handle);
    return handle;
}

struct Request {
    std::unique_ptr<FMOD_ASYNCREADINFO> info = std::make_unique<FMOD_ASYNCREADINFO>();
    std::function<void()> on_done;
    uint8_t data[3]{};
    FMOD_RESULT expected;
    const char *bytes;
    int completions = 0;

    Request(void *handle, FMOD_RESULT status, const char *contents) : expected(status), bytes(contents) {
        info->handle = handle;
        info->sizebytes = sizeof(data);
        info->buffer = data;
        info->bytesread = 99;
        info->userdata = this;
        info->done = done;
    }
    static void F_CALL done(FMOD_ASYNCREADINFO *info, FMOD_RESULT result) {
        auto &r = *static_cast<Request *>(info->userdata);
        assert(++r.completions == 1 && result == r.expected);
        assert(info->bytesread == std::strlen(r.bytes) && !std::memcmp(info->buffer, r.bytes, info->bytesread));
        if (r.on_done) r.on_done();
        r.info.reset(); // No access to the request, not even its handle, after done.
    }
};

static void check_queue() {
    Runner runner;
    runner.finish(); // No scene startup.
    Sts2Audio::direct_reads = true;
    Gate reading, normal_done, reused, cancel_done, last_done;
    Ref source{std::make_shared<Input>(std::tmpfile())};
    source->reading = &reading;
    auto *handle = open_file(source);
    std::weak_ptr<Input> live = source.file;
    source.file.reset();
    Request first(handle, FMOD_OK, "abc");
    Request last(open_file(), FMOD_ERR_FILE_DISKEJECTED, "");
    first.on_done = [&] {
        assert(runner.cancel(first.info.get()) == FMOD_OK); // Re-enter from done.
        assert(Runner::close(handle) == FMOD_OK && !live.expired());
        normal_done.stop();
        // Recycle the address before done returns. Older waiters must not
        // begin waiting for the new cancellation, nor may it wake them early.
        *first.info = *last.info;
        last.info = std::move(first.info);
        assert(runner.enqueue(last.info.get()) == FMOD_OK);
        reused.stop();
    };
    last.on_done = [&] {
        assert(Runner::close(last.info->handle) == FMOD_OK);
        last_done.stop();
    };
    assert(runner.enqueue(first.info.get()) == FMOD_ERR_NOTREADY);
    std::thread starter([&] { runner.start(); });
    runner.start();
    starter.join();
    assert(runner.enqueue(first.info.get()) == FMOD_OK);
    reading.entered.wait();

    auto cancel = [&](Request &request, Signal *blocked = nullptr) {
        return std::thread([&, info = request.info.get(), blocked] {
            ObservedSignal::waiting = blocked;
            assert(runner.cancel(info) == FMOD_OK);
        });
    };
    Signal in_read, in_cancel, in_done, in_last;
    auto early = cancel(first, &in_read);
    in_read.wait();

    // Remove the only queued item. A duplicate cancel cannot return while
    // the first cancel owns the completion, even though the queue is empty.
    Request queued(open_file(), FMOD_ERR_FILE_DISKEJECTED, "");
    queued.on_done = [&] {
        assert(runner.cancel(queued.info.get()) == FMOD_OK);
        assert(Runner::close(queued.info->handle) == FMOD_OK);
        cancel_done.stop();
    };
    assert(runner.enqueue(queued.info.get()) == FMOD_OK);
    auto owner = cancel(queued);
    cancel_done.entered.wait();
    auto duplicate = cancel(queued, &in_cancel);
    in_cancel.wait();
    cancel_done.resume.post();
    owner.join();
    duplicate.join();
    in_read.wait(2); // Unrelated completion woke the reader's cancel; it must wait again.
    reading.resume.post();
    normal_done.entered.wait();
    auto late = cancel(first, &in_done);
    in_done.wait();
    normal_done.resume.post();
    reused.entered.wait();
    auto cancelling = cancel(last);
    last_done.entered.wait();
    auto second = cancel(last, &in_last);
    in_last.wait();

    // Stop with both an active read and an independent cancellation in done.
    // Drain accepted reads in priority order, even after FMOD closes its handle.
    Ref stream{std::make_shared<Input>(std::tmpfile())};
    auto *shared = open_file(stream);
    Request low(shared, FMOD_ERR_FILE_EOF, "ef"), high(shared, FMOD_OK, "abc");
    low.info->offset = 4;
    high.info->priority = 50;
    high.on_done = [&] { assert(!low.completions); Sts2Audio::direct_reads = false; };
    assert(runner.enqueue(low.info.get()) == FMOD_OK && runner.enqueue(high.info.get()) == FMOD_OK);
    assert(Runner::close(shared) == FMOD_OK);
    Signal stopping;
    std::atomic<int> stopped{0};
    auto stop = [&] {
        ObservedSignal::waiting = &stopping;
        ObservedSignal::once = true;
        runner.finish();
        ++stopped;
    };
    std::thread a(stop), b(stop);
    stopping.wait();
    runner.start(); // Can't replace a worker being joined or admit more reads.
    Request next(open_file(), FMOD_OK, "abc");
    assert(runner.enqueue(next.info.get()) == FMOD_ERR_NOTREADY);
    reused.resume.post();
    early.join();
    late.join();
    assert(live.expired());
    stopping.wait(2);
    assert(!stopped && low.completions == 1 && high.completions == 1);
    assert(stream->direct == 1 && stream->buffered == 1);
    last_done.resume.post();
    cancelling.join();
    second.join();
    a.join();
    b.join();
    assert(stopped == 2 && runner.enqueue(next.info.get()) == FMOD_ERR_NOTREADY);
    // On restart remove the last pending read, then let the worker return
    // to the empty queue. Stop exactly as it enters the predicate wait.
    runner.start();
    Gate restarted;
    Signal idle;
    next.on_done = [&] { ObservedSignal::waiting = &idle; restarted.stop(); };
    auto *next_handle = next.info->handle;
    assert(runner.enqueue(next.info.get()) == FMOD_OK);
    restarted.entered.wait();
    Request only(next_handle, FMOD_ERR_FILE_DISKEJECTED, "");
    assert(runner.enqueue(only.info.get()) == FMOD_OK);
    assert(runner.cancel(only.info.get()) == FMOD_OK);
    restarted.resume.post();
    idle.wait();
    runner.finish();
    assert(only.completions == 1 && next.completions == 1 && Runner::close(next_handle) == FMOD_OK);
}

int main() {
    check_failed_open();
    check_queue();
    std::puts("PASS: FMOD open, close, cancellation, request reuse, priority, drain and restart");
}
