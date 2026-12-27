#include "heap_spill.h"

#if defined(VLX_WINDOWS)
// Define NOMINMAX before windows.h so min/max macros do not break std::min.
#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <process.h>
#else
#include <fcntl.h>
#include <unistd.h>
#endif

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>

#include "log.h"

namespace vlx {
namespace {

// Resolves the temporary spill directory: checks VLX_TMPDIR, then TMPDIR (and TEMP/TMP on Windows),
// falling back to /tmp on Unix or "." on Windows.
std::string TempDir() {
    const char* dir = std::getenv("VLX_TMPDIR");
    if (dir == nullptr || *dir == '\0') dir = std::getenv("TMPDIR");
#if defined(VLX_WINDOWS)
    if (dir == nullptr || *dir == '\0') dir = std::getenv("TEMP");
    if (dir == nullptr || *dir == '\0') dir = std::getenv("TMP");
    if (dir == nullptr || *dir == '\0') return ".";
#else
    if (dir == nullptr || *dir == '\0') return "/tmp";
#endif
    std::string s(dir);
#if defined(VLX_WINDOWS)
    while (s.size() > 1 && (s.back() == '/' || s.back() == '\\')) s.pop_back();
#else
    while (s.size() > 1 && s.back() == '/') s.pop_back();
#endif
    return s;
}

#if defined(VLX_WINDOWS)
// Formats the last Win32 error code into a human-readable message.
std::string LastError(const char* what) {
    DWORD code = ::GetLastError();
    char* text = nullptr;
    DWORD len = ::FormatMessageA(
        FORMAT_MESSAGE_ALLOCATE_BUFFER | FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS,
        nullptr, code, 0, reinterpret_cast<char*>(&text), 0, nullptr);
    std::string msg;
    if (len > 0 && text != nullptr) {
        while (len > 0 && (text[len - 1] == '\r' || text[len - 1] == '\n')) len--;
        msg.assign(text, len);
    }
    if (text != nullptr) ::LocalFree(text);
    if (msg.empty()) msg = "error code " + std::to_string(static_cast<unsigned long>(code));
    return std::string(what) + " failed: " + msg;
}
#else
std::string Errno(const char* what) {
    return std::string(what) + " failed: " + std::strerror(errno);
}
#endif

// Two-pass 16-bit LSD radix sort by `src`.
//
// Chosen over std::sort because the background spill thread competes with the FollowReferences
// safepoint callback; linear-time stable counting sort processes >1M edges in ~10-15 ms while
// preserving original arrival order for edges sharing the same source object.
void RadixSortBySrc(RefEdge* data, size_t count, RefEdge* scratch, uint32_t* buckets) {
    constexpr uint32_t kBucketCount = 1u << 16;
    RefEdge* from = data;
    RefEdge* to = scratch;
    for (int pass = 0; pass < 2; pass++) {
        const int shift = pass * 16;
        std::memset(buckets, 0, kBucketCount * sizeof(uint32_t));
        for (size_t i = 0; i < count; i++) {
            buckets[(from[i].src >> shift) & 0xFFFF]++;
        }
        uint32_t sum = 0;
        for (uint32_t b = 0; b < kBucketCount; b++) {
            uint32_t c = buckets[b];
            buckets[b] = sum;
            sum += c;
        }
        for (size_t i = 0; i < count; i++) {
            to[buckets[(from[i].src >> shift) & 0xFFFF]++] = from[i];
        }
        std::swap(from, to);
    }
    // Even number of passes leaves sorted output back in `data` without an extra copy.
}

}  // namespace

// ---------------------------------------------------------------- SpillFile

bool SpillFile::Open(const char* tag, std::string* error) {
    Close();
    char path[512];
#if defined(VLX_WINDOWS)
    std::snprintf(path, sizeof(path), "%s\\vlxheap-%s-%d-%lld.tmp", TempDir().c_str(), tag,
                  static_cast<int>(_getpid()),
                  static_cast<long long>(
                      std::chrono::steady_clock::now().time_since_epoch().count()));
    // FILE_FLAG_DELETE_ON_CLOSE is the Windows equivalent of open + immediate unlink: the file
    // vanishes automatically when the handle closes (even on crash). FILE_ATTRIBUTE_TEMPORARY
    // hints the OS cache manager to avoid eager writeback when memory permits.
    HANDLE h = ::CreateFileA(path, GENERIC_READ | GENERIC_WRITE, 0, nullptr, CREATE_NEW,
                             FILE_ATTRIBUTE_TEMPORARY | FILE_FLAG_DELETE_ON_CLOSE, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        *error = LastError(std::string("create temporary spill file ").append(path).c_str());
        return false;
    }
    handle_ = h;
    written_ = 0;
    return true;
#else
    std::snprintf(path, sizeof(path), "%s/vlxheap-%s-%d-%lld.tmp", TempDir().c_str(), tag,
                  static_cast<int>(getpid()),
                  static_cast<long long>(
                      std::chrono::steady_clock::now().time_since_epoch().count()));
    fd_ = ::open(path, O_RDWR | O_CREAT | O_EXCL, 0600);
    if (fd_ < 0) {
        *error = Errno(std::string("create temporary spill file ").append(path).c_str());
        return false;
    }
    // Unlink immediately while keeping fd_ open so no orphan file remains if the process crashes.
    ::unlink(path);
#if defined(F_NOCACHE)
    // Bypass the OS page cache where supported: spill runs are written once and read sequentially
    // once, so caching them would only evict target JVM heap pages needed by heap traversal.
    ::fcntl(fd_, F_NOCACHE, 1);
#endif
    written_ = 0;
    return true;
#endif  // VLX_WINDOWS
}

#if defined(VLX_WINDOWS)

// Populates an OVERLAPPED structure with a 64-bit file offset for positioned ReadFile/WriteFile
// calls that do not mutate the shared file pointer.
namespace {
OVERLAPPED OffsetOverlapped(uint64_t pos) {
    OVERLAPPED ov;
    std::memset(&ov, 0, sizeof(ov));
    ov.Offset = static_cast<DWORD>(pos & 0xFFFFFFFFull);
    ov.OffsetHigh = static_cast<DWORD>(pos >> 32);
    return ov;
}

// Win32 ReadFile/WriteFile take a 32-bit DWORD byte count; split transfers larger than 1 GB.
DWORD ChunkSize(size_t left) {
    constexpr size_t kMaxChunk = 1u << 30;  // 1 GB fits comfortably in DWORD
    return static_cast<DWORD>(left < kMaxChunk ? left : kMaxChunk);
}
}  // namespace

void SpillFile::Close() {
    if (handle_ != nullptr) {
        ::CloseHandle(static_cast<HANDLE>(handle_));
        handle_ = nullptr;
    }
    written_ = 0;
}

bool SpillFile::Append(const void* data, size_t bytes, uint64_t* offset, std::string* error) {
    if (handle_ == nullptr) {
        *error = "Temporary spill file is not open";
        return false;
    }
    *offset = written_;
    const char* p = static_cast<const char*>(data);
    size_t left = bytes;
    while (left > 0) {
        OVERLAPPED ov = OffsetOverlapped(written_);
        DWORD done = 0;
        if (!::WriteFile(static_cast<HANDLE>(handle_), p, ChunkSize(left), &done, &ov)) {
            *error = LastError("write temporary spill file");
            return false;
        }
        if (done == 0) {
            *error = "Zero bytes written to temporary spill file";
            return false;
        }
        p += done;
        left -= static_cast<size_t>(done);
        written_ += static_cast<uint64_t>(done);
    }
    return true;
}

bool SpillFile::ReadAt(uint64_t offset, void* data, size_t bytes, std::string* error) {
    if (handle_ == nullptr) {
        *error = "Temporary spill file is not open";
        return false;
    }
    char* p = static_cast<char*>(data);
    size_t left = bytes;
    uint64_t pos = offset;
    while (left > 0) {
        OVERLAPPED ov = OffsetOverlapped(pos);
        DWORD done = 0;
        if (!::ReadFile(static_cast<HANDLE>(handle_), p, ChunkSize(left), &done, &ov)) {
            // ReadFile reports EOF via ERROR_HANDLE_EOF as well as done == 0.
            if (::GetLastError() == ERROR_HANDLE_EOF) {
                *error = "Unexpected end of temporary spill file";
            } else {
                *error = LastError("read temporary spill file");
            }
            return false;
        }
        if (done == 0) {
            *error = "Unexpected end of temporary spill file";
            return false;
        }
        p += done;
        left -= static_cast<size_t>(done);
        pos += static_cast<uint64_t>(done);
    }
    return true;
}

#else  // !VLX_WINDOWS

void SpillFile::Close() {
    if (fd_ >= 0) {
        ::close(fd_);
        fd_ = -1;
    }
    written_ = 0;
}

bool SpillFile::Append(const void* data, size_t bytes, uint64_t* offset, std::string* error) {
    if (fd_ < 0) {
        *error = "Temporary spill file is not open";
        return false;
    }
    *offset = written_;
    const char* p = static_cast<const char*>(data);
    size_t left = bytes;
    while (left > 0) {
        ssize_t n = ::pwrite(fd_, p, left, static_cast<off_t>(written_));
        if (n < 0) {
            if (errno == EINTR) continue;
            *error = Errno("write temporary spill file");
            return false;
        }
        p += n;
        left -= static_cast<size_t>(n);
        written_ += static_cast<uint64_t>(n);
    }
    return true;
}

bool SpillFile::ReadAt(uint64_t offset, void* data, size_t bytes, std::string* error) {
    if (fd_ < 0) {
        *error = "Temporary spill file is not open";
        return false;
    }
    char* p = static_cast<char*>(data);
    size_t left = bytes;
    uint64_t pos = offset;
    while (left > 0) {
        ssize_t n = ::pread(fd_, p, left, static_cast<off_t>(pos));
        if (n < 0) {
            if (errno == EINTR) continue;
            *error = Errno("read temporary spill file");
            return false;
        }
        if (n == 0) {
            *error = "Unexpected end of temporary spill file";
            return false;
        }
        p += n;
        left -= static_cast<size_t>(n);
        pos += static_cast<uint64_t>(n);
    }
    return true;
}

#endif  // VLX_WINDOWS

// ------------------------------------------------------------ RefSpillStore

namespace {
// Memory budget split: 4 rotating producer blocks, 1 radix-sort scratch buffer, 1 merge read pool.
constexpr size_t kBlockCount = 4;
constexpr size_t kMinBlockRecords = 64 * 1024;
}  // namespace

RefSpillStore::~RefSpillStore() {
    stopping_.store(true, std::memory_order_release);
    if (writer_.joinable()) writer_.join();
}

bool RefSpillStore::Start(size_t budget_bytes, std::string* error) {
    // Divide budget 4 : 1 : 1 across rotating blocks, radix-sort scratch, and merge read buffers.
    size_t per_block_bytes = budget_bytes / (kBlockCount + 2);
    block_capacity_ = per_block_bytes / sizeof(RefEdge);
    if (block_capacity_ < kMinBlockRecords) block_capacity_ = kMinBlockRecords;
    // Before BeginMerge runs, 3 of the 4 rotating blocks plus the scratch buffer are freed,
    // allowing merge read buffers to reuse those 5 block shares without raising peak memory
    // and avoiding excessive small pread syscalls.
    merge_budget_ = block_capacity_ * sizeof(RefEdge) * (kBlockCount + 1);

    blocks_.resize(kBlockCount);
    for (auto& block : blocks_) {
        block.resize(block_capacity_);
    }
    scratch_.resize(block_capacity_);
    counts_.resize(1u << 16);

    block_start_ = blocks_[0].data();
    fill_ptr_ = block_start_;
    fill_end_ = block_start_ + block_capacity_;

    writer_ = std::thread([this] { WriterLoop(); });
    (void)error;
    return true;
}

void RefSpillStore::RotateBlock() {
    // Blocks rotate only when full, so every published block holds exactly block_capacity_ edges.
    published_.store(head_ + 1, std::memory_order_release);
    head_++;

    // Spin-yield until the background writer frees a block; avoid mutexes or allocations while
    // the target JVM is paused inside FollowReferences.
    while (head_ - consumed_.load(std::memory_order_acquire) >= kBlockCount) {
        if (writer_failed_.load(std::memory_order_acquire)) {
            // Background writer aborted; advance consumed_ so the JVM safepoint callback never
            // deadlocks, and let Finish() report the spill error and discard the dump.
            consumed_.store(head_, std::memory_order_release);
            break;
        }
        stalls_++;
        std::this_thread::yield();
    }

    block_start_ = blocks_[head_ % kBlockCount].data();
    fill_ptr_ = block_start_;
    fill_end_ = block_start_ + block_capacity_;
}

void RefSpillStore::WriterLoop() {
    for (;;) {
        uint64_t consumed = consumed_.load(std::memory_order_relaxed);
        uint64_t published = published_.load(std::memory_order_acquire);
        if (consumed == published) {
            if (stopping_.load(std::memory_order_acquire)) {
                if (consumed == published_.load(std::memory_order_acquire)) break;
                continue;
            }
            std::this_thread::sleep_for(std::chrono::microseconds(200));
            continue;
        }
        // scratch_ and counts_ belong exclusively to the writer thread until Finish() joins it.
        std::vector<RefEdge>& block = blocks_[consumed % kBlockCount];
        size_t count = block_capacity_;
        RadixSortBySrc(block.data(), count, scratch_.data(), counts_.data());
        if (!SortAndWrite(block.data(), count)) {
            // Release the block and signal failure before exiting so the producer callback never spins forever.
            consumed_.store(consumed + 1, std::memory_order_release);
            writer_failed_.store(true, std::memory_order_release);
            break;
        }
        consumed_.store(consumed + 1, std::memory_order_release);
    }
}

bool RefSpillStore::SortAndWrite(RefEdge* data, size_t count) {
    if (count == 0) return true;
    if (!file_.IsOpen()) {
        std::string open_error;
        if (!file_.Open("refs", &open_error)) {
            writer_error_ = open_error;
            return false;
        }
    }
    uint64_t offset = 0;
    std::string write_error;
    if (!file_.Append(data, count * sizeof(RefEdge), &offset, &write_error)) {
        writer_error_ = write_error;
        return false;
    }
    disk_runs_.push_back({offset, static_cast<uint64_t>(count)});
    return true;
}

uint64_t RefSpillStore::size() const {
    uint64_t tail = finished_ ? static_cast<uint64_t>(tail_count_)
                              : static_cast<uint64_t>(fill_ptr_ - block_start_);
    return head_ * static_cast<uint64_t>(block_capacity_) + tail;
}

bool RefSpillStore::Finish(std::string* error) {
    tail_count_ = static_cast<size_t>(fill_ptr_ - block_start_);
    finished_ = true;
    stopping_.store(true, std::memory_order_release);
    if (writer_.joinable()) writer_.join();
    if (!writer_error_.empty()) {
        *error = writer_error_;
        return false;
    }

    // Sort the partially filled final block in place as an in-memory run.
    size_t tail_index = head_ % kBlockCount;
    if (tail_count_ > 0) {
        RadixSortBySrc(blocks_[tail_index].data(), tail_count_, scratch_.data(), counts_.data());
    }
    // Free the remaining blocks and radix-sort buffers before the merge phase allocates read buffers.
    for (size_t i = 0; i < blocks_.size(); i++) {
        if (i != tail_index) {
            std::vector<RefEdge>().swap(blocks_[i]);
        }
    }
    std::vector<RefEdge>().swap(scratch_);
    std::vector<uint32_t>().swap(counts_);
    return true;
}

bool RefSpillStore::BeginMerge(std::string* error) {
    runs_.clear();
    tree_.clear();
    keys_.clear();
    merge_error_.clear();
    valid_ = false;
    merge_read_nanos_ = 0;
    merge_read_count_ = 0;

    size_t run_total = disk_runs_.size() + (tail_count_ > 0 ? 1 : 0);
    if (run_total == 0) return true;

    // Divide the merge read budget evenly across disk runs, clamped between 4K and 1M records.
    size_t per_run = merge_budget_ / sizeof(RefEdge) / (disk_runs_.empty() ? 1 : disk_runs_.size());
    if (per_run < 4096) per_run = 4096;
    if (per_run > 1u << 20) per_run = 1u << 20;
    per_run_records_ = per_run;

    runs_.resize(run_total);
    for (size_t i = 0; i < disk_runs_.size(); i++) {
        RunCursor& cursor = runs_[i];
        cursor.offset = disk_runs_[i].offset;
        cursor.remaining = disk_runs_[i].count;
        cursor.buf.resize(per_run);
        if (!Refill(&cursor)) {
            if (!merge_error_.empty()) {
                *error = merge_error_;
                return false;
            }
        }
    }
    if (tail_count_ > 0) {
        RunCursor& cursor = runs_.back();
        cursor.in_memory = true;
        cursor.items = blocks_[head_ % kBlockCount].data();
        cursor.pos = 0;
        cursor.len = tail_count_;
    }

    // Initialize the loser tree with the minimum-key sentinel in every internal node,
    // then replay each run from right to left to establish the initial tournament state.
    const uint32_t run_count = static_cast<uint32_t>(runs_.size());
    keys_.assign(run_count + 1, kExhaustedKey);
    keys_[run_count] = kLowestKey;
    for (uint32_t i = 0; i < run_count; i++) {
        if (runs_[i].pos < runs_[i].len) {
            keys_[i] = MakeKey(runs_[i].items[runs_[i].pos].src, i);
        }
    }
    tree_.assign(run_count, run_count);
    for (uint32_t i = run_count; i-- > 0;) {
        AdjustTree(i);
    }
    PullNext();
    return true;
}

void RefSpillStore::AdjustTree(uint32_t run_index) {
    const uint32_t run_count = static_cast<uint32_t>(runs_.size());
    uint32_t carrier = run_index;
    for (uint32_t node = (run_index + run_count) / 2; node > 0; node /= 2) {
        if (keys_[carrier] > keys_[tree_[node]]) {
            // Current candidate lost this match; leave it at `node` and advance the winner upward.
            std::swap(carrier, tree_[node]);
        }
    }
    tree_[0] = carrier;
}

bool RefSpillStore::Refill(RunCursor* cursor) {
    if (cursor->in_memory || cursor->remaining == 0) {
        cursor->pos = 0;
        cursor->len = 0;
        return false;
    }
    size_t want = cursor->buf.size();
    if (static_cast<uint64_t>(want) > cursor->remaining) {
        want = static_cast<size_t>(cursor->remaining);
    }
    std::string read_error;
    const int64_t read_begin = SpillNanoTime();
    bool ok = file_.ReadAt(cursor->offset, cursor->buf.data(), want * sizeof(RefEdge), &read_error);
    merge_read_nanos_ += SpillNanoTime() - read_begin;
    merge_read_count_++;
    if (!ok) {
        if (merge_error_.empty()) merge_error_ = read_error;
        cursor->pos = 0;
        cursor->len = 0;
        return false;
    }
    cursor->items = cursor->buf.data();
    cursor->pos = 0;
    cursor->len = want;
    cursor->offset += static_cast<uint64_t>(want) * sizeof(RefEdge);
    cursor->remaining -= want;
    return true;
}

void RefSpillStore::PullNext() {
    if (tree_.empty()) {
        valid_ = false;
        return;
    }
    const uint32_t index = tree_[0];
    // If the overall winner is exhausted (or points to the sentinel slot), all runs are drained.
    if (index >= runs_.size() || keys_[index] == kExhaustedKey) {
        valid_ = false;
        return;
    }

    RunCursor& cursor = runs_[index];
    current_ = cursor.items[cursor.pos];
    valid_ = true;
    cursor.pos++;
    if (cursor.pos >= cursor.len && !Refill(&cursor)) {
        keys_[index] = kExhaustedKey;
    } else {
        keys_[index] = MakeKey(cursor.items[cursor.pos].src, index);
    }
    AdjustTree(index);
}

void RefSpillStore::Release() {
    stopping_.store(true, std::memory_order_release);
    if (writer_.joinable()) writer_.join();
    std::vector<RunCursor>().swap(runs_);
    std::vector<uint32_t>().swap(tree_);
    std::vector<uint64_t>().swap(keys_);
    std::vector<std::vector<RefEdge>>().swap(blocks_);
    std::vector<RefEdge>().swap(scratch_);
    std::vector<uint32_t>().swap(counts_);
    std::vector<RunInfo>().swap(disk_runs_);
    file_.Close();
    valid_ = false;
}

}  // namespace vlx
