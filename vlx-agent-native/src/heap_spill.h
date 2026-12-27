#ifndef VLX_HEAP_SPILL_H
#define VLX_HEAP_SPILL_H

#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <iterator>
#include <string>
#include <thread>
#include <vector>

// Disk-backed spill containers for heap traversal.
//
// Because the agent runs inside the profiled JVM process, traversing a large heap must not
// buffer hundreds of megabytes of reference edges in native memory. Two facilities are provided:
//   RefSpillStore   Collects reference edges during traversal, hands full blocks to a background
//                   thread for radix sorting and disk spilling, and k-way merges the sorted runs
//                   into a stream grouped by source object ID once traversal finishes.
//   SpillVector<T>  Append-only, forward-iterable container that spills older chunks to an
//                   unlinked temporary file once its memory budget is reached, exposing size()
//                   and forward iterators compatible with snapshot serialization.

namespace vlx {

// Monotonic nanosecond clock kept local so heap_spill does not depend on profiler.h.
inline int64_t SpillNanoTime() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// A single heap reference edge: `src` is source object ID, `dst` is target object ID, and
// `kind_and_name` packs reference kind in the low 8 bits and field index / name_idx in the high 24 bits.
struct RefEdge {
    uint32_t src;
    uint32_t dst;
    uint32_t kind_and_name;
};

// Temporary spill file unlinked immediately upon creation (or opened with DELETE_ON_CLOSE on Windows)
// so file descriptors remain usable while leaving no orphan files on disk if the process crashes.
class SpillFile {
public:
    SpillFile() = default;
    ~SpillFile() { Close(); }
    SpillFile(const SpillFile&) = delete;
    SpillFile& operator=(const SpillFile&) = delete;

    // `tag` is embedded in the temporary filename for diagnostics before immediate unlinking.
    bool Open(const char* tag, std::string* error);
    void Close();
#if defined(VLX_WINDOWS)
    bool IsOpen() const { return handle_ != nullptr; }
#else
    bool IsOpen() const { return fd_ >= 0; }
#endif

    // Appends `bytes` sequentially and writes the starting file offset to `*offset`.
    bool Append(const void* data, size_t bytes, uint64_t* offset, std::string* error);
    bool ReadAt(uint64_t offset, void* data, size_t bytes, std::string* error);

    uint64_t size() const { return written_; }

private:
#if defined(VLX_WINDOWS)
    // Windows lacks pread/pwrite; uses ReadFile/WriteFile with explicit OVERLAPPED offsets for
    // thread-safe positioned I/O. Stored as void* to avoid including windows.h in this header.
    void* handle_ = nullptr;
#else
    int fd_ = -1;
#endif
    uint64_t written_ = 0;
};

// Append-only, sequentially readable array that spills to a temporary file past its memory budget.
//
// Differs from std::vector in two ways: elements can only be appended via push_back (no random writes),
// and only one active iterator should traverse it at a time (shares a single read cache buffer).
// Matches the write-once, read-once access pattern of heap snapshot object and reference tables.
template <typename T>
class SpillVector {
public:
    SpillVector() = default;
    ~SpillVector() = default;
    SpillVector(const SpillVector&) = delete;
    SpillVector& operator=(const SpillVector&) = delete;

    // Sets maximum in-memory buffer size in bytes before flushing to the temporary spill file.
    void SetMemoryBudget(size_t bytes) { budget_ = bytes < sizeof(T) ? sizeof(T) : bytes; }

    void push_back(const T& value) {
        mem_.push_back(value);
        size_++;
        if (mem_.size() * sizeof(T) >= budget_) {
            FlushToFile();
        }
    }

    size_t size() const { return size_; }
    bool empty() const { return size_ == 0; }
    bool spilled() const { return file_.IsOpen(); }
    // Set if any spill file I/O failed; callers must check failed() before writing a snapshot
    // because failed reads zero-fill the cache buffer.
    bool failed() const { return !error_.empty(); }
    const std::string& error() const { return error_; }

    // Separate spill write and read timings so I/O overhead can be distinguished from CPU work.
    int64_t write_nanos() const { return write_nanos_; }
    int64_t read_nanos() const { return read_nanos_; }
    uint64_t read_count() const { return read_count_; }

    void clear() {
        mem_.clear();
        mem_.shrink_to_fit();
        file_.Close();
        size_ = 0;
        on_disk_ = 0;
        error_.clear();
        cache_.clear();
        cache_.shrink_to_fit();
        cache_begin_ = 0;
        cache_end_ = 0;
        write_nanos_ = 0;
        read_nanos_ = 0;
        read_count_ = 0;
    }

    class const_iterator {
    public:
        using iterator_category = std::forward_iterator_tag;
        using value_type = T;
        using difference_type = std::ptrdiff_t;
        using pointer = const T*;
        using reference = const T&;

        const_iterator() = default;
        const T& operator*() const { return owner_->At(index_); }
        const T* operator->() const { return &owner_->At(index_); }
        const_iterator& operator++() {
            index_++;
            return *this;
        }
        bool operator==(const const_iterator& other) const { return index_ == other.index_; }
        bool operator!=(const const_iterator& other) const { return index_ != other.index_; }

    private:
        friend class SpillVector;
        const_iterator(const SpillVector* owner, size_t index) : owner_(owner), index_(index) {}
        const SpillVector* owner_ = nullptr;
        size_t index_ = 0;
    };

    const_iterator begin() const { return const_iterator(this, 0); }
    const_iterator end() const { return const_iterator(this, size_); }

private:
    // Records per read syscall (~256 KB buffer, at least 1024 elements).
    static size_t CacheCapacity() {
        size_t by_bytes = (256 * 1024) / sizeof(T);
        return by_bytes < 1024 ? 1024 : by_bytes;
    }

    const T& At(size_t index) const {
        if (index >= on_disk_) {
            return mem_[index - on_disk_];
        }
        if (index < cache_begin_ || index >= cache_end_) {
            FillCache(index);
        }
        return cache_[index - cache_begin_];
    }

    void FlushToFile() {
        if (mem_.empty()) return;
        if (!file_.IsOpen()) {
            std::string open_error;
            if (!file_.Open("data", &open_error)) {
                // If opening the spill file fails, fall back to keeping data in memory rather than losing records.
                if (error_.empty()) error_ = open_error;
                budget_ = SIZE_MAX;
                return;
            }
        }
        uint64_t offset = 0;
        std::string write_error;
        const int64_t begin = SpillNanoTime();
        bool ok = file_.Append(mem_.data(), mem_.size() * sizeof(T), &offset, &write_error);
        write_nanos_ += SpillNanoTime() - begin;
        if (!ok) {
            if (error_.empty()) error_ = write_error;
            budget_ = SIZE_MAX;
            return;
        }
        on_disk_ += mem_.size();
        mem_.clear();
    }

    void FillCache(size_t index) const {
        size_t capacity = CacheCapacity();
        size_t count = on_disk_ - index;
        if (count > capacity) count = capacity;
        cache_.resize(capacity);
        std::string read_error;
        const int64_t begin = SpillNanoTime();
        bool ok = file_.ReadAt(static_cast<uint64_t>(index) * sizeof(T), cache_.data(),
                               count * sizeof(T), &read_error);
        read_nanos_ += SpillNanoTime() - begin;
        read_count_++;
        if (!ok) {
            if (error_.empty()) error_ = read_error;
            std::memset(cache_.data(), 0, capacity * sizeof(T));
        }
        cache_begin_ = index;
        cache_end_ = index + count;
    }

    std::vector<T> mem_;
    mutable SpillFile file_;
    size_t size_ = 0;
    size_t on_disk_ = 0;
    size_t budget_ = 8u << 20;
    mutable std::string error_;

    // Read cache for sequential forward iteration.
    mutable std::vector<T> cache_;
    mutable size_t cache_begin_ = 0;
    mutable size_t cache_end_ = 0;

    int64_t write_nanos_ = 0;
    mutable int64_t read_nanos_ = 0;
    mutable uint64_t read_count_ = 0;
};

// Spills and sorts heap reference edges during FollowReferences.
//
// The FollowReferences safepoint callback appends edges into the active block and rotates full
// blocks to a background writer thread via lock-free atomics (no mutexes, allocations, or file I/O
// on the paused JVM callback thread).
class RefSpillStore {
public:
    RefSpillStore() = default;
    ~RefSpillStore();
    RefSpillStore(const RefSpillStore&) = delete;
    RefSpillStore& operator=(const RefSpillStore&) = delete;

    // `budget_bytes` caps native memory used by this store: split into 6 shares during traversal
    // (4 rotating blocks, 1 sort scratch buffer, 1 merge reserve). After Finish() frees 3 blocks
    // and the scratch buffer, BeginMerge() reuses 5 shares for run read buffers at identical peak RAM.
    bool Start(size_t budget_bytes, std::string* error);

    // Must be called exclusively from the FollowReferences callback thread.
    void Append(uint32_t src, uint32_t dst, uint32_t kind_and_name) {
        fill_ptr_->src = src;
        fill_ptr_->dst = dst;
        fill_ptr_->kind_and_name = kind_and_name;
        if (++fill_ptr_ == fill_end_) {
            RotateBlock();
        }
    }

    // Stops the background writer thread and sorts the final partially filled block.
    bool Finish(std::string* error);

    uint64_t size() const;
    uint64_t run_count() const { return static_cast<uint64_t>(runs_.size()); }
    uint64_t stall_count() const { return stalls_; }
    uint64_t spilled_bytes() const { return file_.size(); }

    // ---- K-way merge reader: call BeginMerge(), then iterate with Valid() / Current() / Advance(). ----
    bool BeginMerge(std::string* error);
    bool Valid() const { return valid_; }
    const RefEdge& Current() const { return current_; }
    void Advance() { PullNext(); }
    bool failed() const { return !merge_error_.empty(); }
    const std::string& error() const { return merge_error_; }

    // Cumulative disk read time, syscall count, and per-run buffer size during the merge phase.
    int64_t merge_read_nanos() const { return merge_read_nanos_; }
    uint64_t merge_read_count() const { return merge_read_count_; }
    size_t merge_read_records() const { return per_run_records_; }

    // Frees all buffers and closes the temporary spill file after merging completes.
    void Release();

private:
    // Cursor over one sorted run (buffered in chunks for disk runs, or pointing directly at memory).
    struct RunCursor {
        const RefEdge* items = nullptr;
        size_t pos = 0;
        size_t len = 0;
        uint64_t offset = 0;     // Next unread byte offset in spill file
        uint64_t remaining = 0;  // Remaining unread records on disk
        std::vector<RefEdge> buf;
        bool in_memory = false;
    };

    // 64-bit tournament sort key for the head record of each run.
    //
    // Packs `src` in the upper 32 bits and `run_index + 1` in the lower 32 bits so ties break
    // by chronological run order (preserving original edge arrival order given stable per-run sorts).
    // Adding 1 reserves 0 as kLowestKey (sentinel for tree initialization) and UINT64_MAX as kExhaustedKey.
    static constexpr uint64_t kLowestKey = 0;
    static constexpr uint64_t kExhaustedKey = ~static_cast<uint64_t>(0);
    static uint64_t MakeKey(uint32_t src, uint32_t run_index) {
        return (static_cast<uint64_t>(src) << 32) | (static_cast<uint64_t>(run_index) + 1);
    }

    // Updates the tournament path from `run_index` up to the root after advancing that run's head.
    void AdjustTree(uint32_t run_index);

    void RotateBlock();
    void WriterLoop();
    bool SortAndWrite(RefEdge* data, size_t count);
    bool Refill(RunCursor* cursor);
    void PullNext();

    // ---- Traversal-phase state ----
    std::vector<std::vector<RefEdge>> blocks_;
    size_t block_capacity_ = 0;
    RefEdge* fill_ptr_ = nullptr;
    RefEdge* fill_end_ = nullptr;
    RefEdge* block_start_ = nullptr;
    uint64_t head_ = 0;  // Monotonic block index owned by the producer callback thread
    std::atomic<uint64_t> published_{0};
    std::atomic<uint64_t> consumed_{0};
    std::atomic<bool> stopping_{false};
    // Set if background disk writing fails so the producer stops waiting instead of hanging the JVM.
    std::atomic<bool> writer_failed_{false};
    uint64_t stalls_ = 0;
    size_t tail_count_ = 0;
    bool finished_ = false;

    std::thread writer_;
    std::string writer_error_;
    std::vector<RefEdge> scratch_;   // Radix-sort scratch buffer
    std::vector<uint32_t> counts_;   // Radix-sort bucket histogram

    SpillFile file_;
    struct RunInfo {
        uint64_t offset;
        uint64_t count;
    };
    std::vector<RunInfo> disk_runs_;
    size_t merge_budget_ = 0;

    // ---- Merge-phase state ----
    std::vector<RunCursor> runs_;
    // Tournament loser tree: tree_[0] holds the overall winner (run with minimum key), while
    // tree_[i > 0] stores the loser of internal match node i.
    //
    // Uses ~log2(R) comparisons per edge versus ~3*log2(R) for a binary heap (pop_heap + push_heap),
    // saving significant CPU time across tens of millions of edges.
    std::vector<uint32_t> tree_;
    // Current head key per run, plus one trailing slot for kLowestKey sentinel.
    std::vector<uint64_t> keys_;
    RefEdge current_{0, 0, 0};
    bool valid_ = false;
    std::string merge_error_;
    int64_t merge_read_nanos_ = 0;
    uint64_t merge_read_count_ = 0;
    size_t per_run_records_ = 0;
};

}  // namespace vlx

#endif  // VLX_HEAP_SPILL_H
