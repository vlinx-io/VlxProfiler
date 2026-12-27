#include "log.h"

#include <cstdarg>
#include <cstring>
#include <ctime>

namespace vlx {
namespace {

LogLevel g_level = LogLevel::kInfo;

const char* LevelName(LogLevel level) {
    switch (level) {
        case LogLevel::kTrace: return "TRACE";
        case LogLevel::kDebug: return "DEBUG";
        case LogLevel::kInfo: return "INFO ";
        case LogLevel::kWarn: return "WARN ";
        case LogLevel::kError: return "ERROR";
        default: return "?????";
    }
}

// Strips directory prefixes so log lines show only the source filename.
const char* BaseName(const char* path) {
    const char* slash = std::strrchr(path, '/');
#if defined(VLX_WINDOWS)
    // MSVC expands __FILE__ with backslashes; check both '/' and '\\'.
    const char* backslash = std::strrchr(path, '\\');
    if (backslash != nullptr && (slash == nullptr || backslash > slash)) slash = backslash;
#endif
    return slash != nullptr ? slash + 1 : path;
}

}  // namespace

void SetLogLevel(LogLevel level) { g_level = level; }

LogLevel GetLogLevel() { return g_level; }

void LogAt(LogLevel level, const char* file, int line, const char* fmt, ...) {
    char time_buf[32];
    std::time_t now = std::time(nullptr);
    std::tm tm_buf{};
#if defined(VLX_WINDOWS)
    localtime_s(&tm_buf, &now);
#else
    localtime_r(&now, &tm_buf);
#endif
    std::strftime(time_buf, sizeof(time_buf), "%Y-%m-%d %H:%M:%S", &tm_buf);

    std::fprintf(stderr, "%s [%s] [vlx:%s:%d] ", time_buf, LevelName(level),
                 BaseName(file), line);

    std::va_list args;
    va_start(args, fmt);
    std::vfprintf(stderr, fmt, args);
    va_end(args);

    std::fputc('\n', stderr);
    std::fflush(stderr);
}

}  // namespace vlx
