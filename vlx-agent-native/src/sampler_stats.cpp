#include <atomic>

#include "sampler.h"

// Registry for reading sampling quality statistics.
//
// Tracks which sampler backend is active so the snapshot writer does not need to know
// whether signal or JVMTI sampling ran. Each sampler maintains its own counters and
// registers its stats provider callback on startup.

namespace vlx {
namespace {

// Store a plain function pointer rather than an object pointer. On the JVM shutdown path
// the sampler instance may already be destroyed, whereas the underlying counters are
// file-scope atomics that remain valid until process exit.
std::atomic<SamplingStatsProvider> g_provider{nullptr};

}  // namespace

void SetSamplingStatsProvider(SamplingStatsProvider provider) {
    g_provider.store(provider, std::memory_order_release);
}

bool GetSamplingStats(SamplingStats* out) {
    SamplingStatsProvider provider = g_provider.load(std::memory_order_acquire);
    if (provider == nullptr) return false;
    provider(out);
    return true;
}

}  // namespace vlx
