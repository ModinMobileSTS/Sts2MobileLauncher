#pragma once

#include "fmod-audible.h"
#include <algorithm>
#include <condition_variable>
#include <list>
#include <mutex>
#include <new>
#include <pthread.h>
#include <utility>

namespace Sts2Audio {
// FMOD 2.03: only an accepted read gets a done(). Cancellation must either
// prevent that read or wait for it, including the call transferring it back.
template <typename Ref, typename Condition = std::condition_variable>
class FileRunner {
    struct Handle {
        Ref file;
        bool bank;
        uint64_t cursor = UINT64_MAX;
        std::atomic<unsigned> owners{1}; // FMOD open, plus one lease per accepted read

        FMOD_RESULT read(FMOD_ASYNCREADINFO &info) {
            if (bank && direct_reads.load(std::memory_order_relaxed)) {
                return read_bank(*file.ptr(), cursor, info);
            }
            cursor = UINT64_MAX;
            file->seek(info.offset);
            const auto buffer = file->get_buffer(info.sizebytes);
            const auto size = buffer.size();
            if (size) std::memcpy(info.buffer, buffer.ptr(), size);
            info.bytesread = size;
            return size < info.sizebytes ? FMOD_ERR_FILE_EOF : FMOD_OK;
        }
    };

    // A node moves from pending to active under the same lock. Waiters pin
    // the node, NOT the FMOD request: done may free or reuse its address.
    struct Job {
        explicit Job(FMOD_ASYNCREADINFO *request) : info(request), key(reinterpret_cast<uintptr_t>(request)) {}
        FMOD_ASYNCREADINFO *info;
        uintptr_t key;
        pthread_t owner{};
        unsigned waiters = 0;
    };
    using Jobs = std::list<Job>;
    Jobs pending, active;
    std::mutex mutex;
    Condition work, changed;
    enum { Stopped, Running, Stopping } state = Stopped;
    pthread_t worker{};

    void serve(std::unique_lock<std::mutex> &lock, typename Jobs::iterator job, bool cancelled) {
        active.splice(active.begin(), pending, job);
        auto *info = std::exchange(job->info, nullptr);
        job->owner = pthread_self();
        lock.unlock();

        auto *handle = static_cast<Handle *>(info->handle);
        info->bytesread = 0;
        const auto result = cancelled ? FMOD_ERR_FILE_DISKEJECTED : handle->read(*info);
        info->done(info, result); // Last access to info; FMOD can close or re-enter here.
        close(handle); // Release our own lease, not the potentially recycled info->handle.

        lock.lock();
        job->key = 0;
        if (job->waiters) {
            changed.notify_all();
        } else {
            active.erase(job);
            if (state == Stopping) changed.notify_all();
        }
    }

    void run() {
        std::unique_lock<std::mutex> lock(mutex);
        for (;;) {
            work.wait(lock, [this] { return state == Stopping || !pending.empty(); });
            if (pending.empty()) return;
            serve(lock, pending.begin(), false);
        }
    }

public:
    static FileRunner *get_singleton() {
        static FileRunner runner;
        return &runner;
    }

    ~FileRunner() { finish(); }

    void start() {
        std::lock_guard<std::mutex> lock(mutex);
        if (state != Stopped) return;
        // Android builds without exceptions. Keep admission closed if the
        // OS can't start a worker instead of terminating in std::thread.
        if (pthread_create(&worker, nullptr, [](void *self) -> void * {
                static_cast<FileRunner *>(self)->run();
                return nullptr;
            }, this) == 0) state = Running;
    }

    void finish() {
        std::unique_lock<std::mutex> lock(mutex);
        if (state != Running) {
            changed.wait(lock, [this] { return state != Stopping; });
            return;
        }
        state = Stopping;
        work.notify_one();
        lock.unlock();
        pthread_join(worker, nullptr); // Drain accepted work; never join under the queue lock.
        lock.lock();
        // A cancelling FMOD thread may still be inside done, or waking waiters.
        changed.wait(lock, [this] { return active.empty(); });
        state = Stopped;
        changed.notify_all();
    }

    FMOD_RESULT enqueue(FMOD_ASYNCREADINFO *info) {
        std::lock_guard<std::mutex> lock(mutex);
        if (state != Running) return FMOD_ERR_NOTREADY;
        if (info->priority >= 50) pending.emplace_front(info);
        else pending.emplace_back(info);
        static_cast<Handle *>(info->handle)->owners.fetch_add(1, std::memory_order_relaxed);
        work.notify_one();
        return FMOD_OK;
    }

    FMOD_RESULT cancel(FMOD_ASYNCREADINFO *info) {
        const auto matches = [key = reinterpret_cast<uintptr_t>(info)](const Job &j) { return j.key == key; };
        std::unique_lock<std::mutex> lock(mutex);
        auto queued = std::find_if(pending.begin(), pending.end(), matches);
        if (queued != pending.end()) {
            serve(lock, queued, true);
        } else {
            auto job = std::find_if(active.begin(), active.end(), matches);
            // A synchronous re-entry from this very done cannot wait for itself.
            if (job != active.end() && !pthread_equal(job->owner, pthread_self())) {
                ++job->waiters;
                changed.wait(lock, [job] { return !job->key; });
                if (!--job->waiters) {
                    active.erase(job);
                    if (state == Stopping) changed.notify_all();
                }
            }
        }
        return FMOD_OK; // DISKEJECTED is the read result, not an error cancelling it.
    }

    template <typename Error>
    static FMOD_RESULT open(const char *name, unsigned *size, void **out, const Ref &file, Error ok) {
        // utopia-rise/fmod-gdextension a3ca505: FMOD also closes failed opens.
        *size = 0;
        *out = nullptr;
        if (!file.is_valid() || file->get_error() != ok) return FMOD_ERR_FILE_NOTFOUND;
        auto *handle = new (std::nothrow) Handle{file, bank_path(name)};
        if (!handle) return FMOD_ERR_MEMORY;
        *size = file->get_length();
        *out = handle;
        return FMOD_OK;
    }

    static FMOD_RESULT close(void *opaque) {
        auto *handle = static_cast<Handle *>(opaque);
        if (handle && handle->owners.fetch_sub(1, std::memory_order_acq_rel) == 1) delete handle;
        return FMOD_OK;
    }
};
} // namespace Sts2Audio
