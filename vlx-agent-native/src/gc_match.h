#pragma once

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <vector>

namespace vlx {

// Estimates the constant clock offset between Java-side GC details and JVMTI GC pause events.
//
// Java-side GC detail timestamps are derived from JVM uptime, whereas GcInfo start times use a
// different epoch: HotSpot uptime starts at os::init while GcInfo timestamps start at
// Management::init, separated by native agent initialization. On a Windows x64 host this gap was
// measured at 68-77 ms (much shorter on macOS and Linux). When the offset exceeds the pairing
// window, pause events match against subsequent GC cycles or fail to pair near the end.
//
// Rather than guessing the two epochs, estimate the shift directly from the timestamps: evaluate
// candidate offsets between each of the first sample_limit details and pause events within
// search_range, choosing the offset that places the most shifted details within tolerance of a
// pause event (breaking ties toward smaller magnitude, or returning 0 if none match).
//
// Both input vectors must be sorted in ascending timestamp order.
inline int64_t EstimateGcDetailOffset(const std::vector<int64_t>& detail_starts,
                                      const std::vector<int64_t>& event_starts,
                                      int64_t tolerance, int64_t search_range,
                                      size_t sample_limit) {
    if (detail_starts.empty() || event_starts.empty()) return 0;
    const size_t sample = std::min(detail_starts.size(), sample_limit);

    auto near_event = [&](int64_t t) {
        auto it = std::lower_bound(event_starts.begin(), event_starts.end(), t - tolerance);
        return it != event_starts.end() && *it <= t + tolerance;
    };
    auto score = [&](int64_t offset) {
        size_t hits = 0;
        for (size_t i = 0; i < sample; i++) {
            if (near_event(detail_starts[i] + offset)) hits++;
        }
        return hits;
    };

    std::vector<int64_t> candidates;
    for (size_t i = 0; i < sample; i++) {
        auto it = std::lower_bound(event_starts.begin(), event_starts.end(),
                                   detail_starts[i] - search_range);
        for (; it != event_starts.end() && *it <= detail_starts[i] + search_range; ++it) {
            // GC detail timestamps have millisecond resolution; quantize candidates to 1 ms to deduplicate.
            candidates.push_back((*it - detail_starts[i]) / 1000000 * 1000000);
        }
    }
    std::sort(candidates.begin(), candidates.end());
    candidates.erase(std::unique(candidates.begin(), candidates.end()), candidates.end());

    int64_t best = 0;
    size_t best_score = score(0);
    for (int64_t c : candidates) {
        size_t s = score(c);
        if (s > best_score || (s == best_score && std::llabs(c) < std::llabs(best))) {
            best = c;
            best_score = s;
        }
    }
    return best_score == 0 ? 0 : best;
}

}  // namespace vlx
