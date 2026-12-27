#ifndef VLX_LOG_H
#define VLX_LOG_H

#include <cstdio>

namespace vlx {

enum class LogLevel {
    kTrace = 0,
    kDebug = 1,
    kInfo = 2,
    kWarn = 3,
    kError = 4,
    kOff = 5,
};

void SetLogLevel(LogLevel level);
LogLevel GetLogLevel();

// Enable compile-time printf format checking on GCC/Clang (format string at arg 4, varargs at arg 5).
#if defined(_MSC_VER)
#define VLX_PRINTF_FORMAT(fmt_index, first_arg_index)
#else
#define VLX_PRINTF_FORMAT(fmt_index, first_arg_index) \
    __attribute__((format(printf, fmt_index, first_arg_index)))
#endif

// NOT async-signal-safe; never call from a signal handler. Signal handlers must use raw write(2)
// with constant strings if diagnostics are needed.
void LogAt(LogLevel level, const char* file, int line, const char* fmt, ...)
    VLX_PRINTF_FORMAT(4, 5);

#define VLX_LOG(level, ...)                                        \
    do {                                                           \
        if (::vlx::GetLogLevel() <= (level)) {                     \
            ::vlx::LogAt((level), __FILE__, __LINE__, __VA_ARGS__); \
        }                                                          \
    } while (0)

#define VLX_TRACE(...) VLX_LOG(::vlx::LogLevel::kTrace, __VA_ARGS__)
#define VLX_DEBUG(...) VLX_LOG(::vlx::LogLevel::kDebug, __VA_ARGS__)
#define VLX_INFO(...) VLX_LOG(::vlx::LogLevel::kInfo, __VA_ARGS__)
#define VLX_WARN(...) VLX_LOG(::vlx::LogLevel::kWarn, __VA_ARGS__)
#define VLX_ERROR(...) VLX_LOG(::vlx::LogLevel::kError, __VA_ARGS__)

}  // namespace vlx

#endif  // VLX_LOG_H
