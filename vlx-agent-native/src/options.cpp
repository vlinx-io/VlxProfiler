#include "options.h"

#include <fstream>

#include <cctype>
#include <cstdlib>
#include <cstring>
#include <vector>

#if defined(VLX_WINDOWS)
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <shellapi.h>
#include <cwchar>
#include <cwctype>
// CommandLineToArgvW lives in shell32, which is not listed in CMake link libraries by default.
#pragma comment(lib, "shell32.lib")
#endif

namespace vlx {
namespace {

#if defined(VLX_WINDOWS)

std::string WideToBytes(UINT code_page, const std::wstring& text) {
    if (text.empty()) return std::string();
    int size = WideCharToMultiByte(code_page, 0, text.data(), static_cast<int>(text.size()),
                                   nullptr, 0, nullptr, nullptr);
    if (size <= 0) return std::string();
    std::string out(static_cast<size_t>(size), '\0');
    WideCharToMultiByte(code_page, 0, text.data(), static_cast<int>(text.size()), &out[0], size,
                        nullptr, nullptr);
    return out;
}

std::wstring BytesToWide(UINT code_page, const std::string& text) {
    if (text.empty()) return std::wstring();
    int size = MultiByteToWideChar(code_page, 0, text.data(), static_cast<int>(text.size()),
                                   nullptr, 0);
    if (size <= 0) return std::wstring();
    std::wstring out(static_cast<size_t>(size), L'\0');
    MultiByteToWideChar(code_page, 0, text.data(), static_cast<int>(text.size()), &out[0], size);
    return out;
}

// Pure ASCII without '?' cannot have lost characters during ANSI code page conversion,
// since lossy code page conversion only alters non-ASCII characters and maps unrepresentable
// ones to '?'.
bool CannotHaveLostAnything(const std::string& text) {
    for (unsigned char c : text) {
        if (c >= 0x80 || c == '?') return false;
    }
    return true;
}

bool IsValidUtf8(const std::string& text) {
    // MB_ERR_INVALID_CHARS rejects malformed UTF-8 sequences instead of substituting U+FFFD.
    if (text.empty()) return true;
    return MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, text.data(),
                               static_cast<int>(text.size()), nullptr, 0) > 0;
}

std::wstring OwnModulePath() {
    // Query the module containing a static variable defined inside this DLL.
    static int anchor = 0;
    HMODULE module = nullptr;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS |
                                GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            reinterpret_cast<LPCWSTR>(&anchor), &module)) {
        return std::wstring();
    }
    wchar_t buffer[4096];
    DWORD length = GetModuleFileNameW(module, buffer, static_cast<DWORD>(sizeof(buffer) / sizeof(buffer[0])));
    if (length == 0 || length >= sizeof(buffer) / sizeof(buffer[0])) return std::wstring();
    return std::wstring(buffer, length);
}

// Canonicalize to an absolute, lowercase, backslash-separated path for case-insensitive
// comparison on Windows (where D:/a/b.dll and d:\A\B.DLL refer to the same file).
std::wstring NormalizePath(const std::wstring& path) {
    wchar_t buffer[4096];
    DWORD length = GetFullPathNameW(path.c_str(), static_cast<DWORD>(sizeof(buffer) / sizeof(buffer[0])), buffer, nullptr);
    std::wstring out = (length == 0 || length >= sizeof(buffer) / sizeof(buffer[0]))
                           ? path
                           : std::wstring(buffer, length);
    for (wchar_t& c : out) {
        if (c == L'/') c = L'\\';
        c = static_cast<wchar_t>(towlower(c));
    }
    return out;
}

// Checks whether the command-line `-agentpath:` / `-agentlib:` argument refers to this DLL.
// `-agentpath:` carries a full path; `-agentlib:` carries a bare library name without
// directory or `.dll` extension.
bool LibraryIsThisModule(const std::wstring& library, bool is_agentlib,
                         const std::wstring& own_path) {
    if (own_path.empty()) return false;
    if (!is_agentlib) return NormalizePath(library) == NormalizePath(own_path);
    std::wstring base = own_path;
    size_t slash = base.find_last_of(L"/\\");
    if (slash != std::wstring::npos) base = base.substr(slash + 1);
    if (base.size() > 4 && _wcsicmp(base.c_str() + base.size() - 4, L".dll") == 0) {
        base.resize(base.size() - 4);
    }
    return _wcsicmp(base.c_str(), library.c_str()) == 0;
}

// Recovers the original UTF-8 option string from the process wide command line, or returns
// an empty string if no match is found.
//
// Matching requires the wide option substring converted via `CP_ACP` to equal `raw` byte-for-byte
// (mirroring the JVM launcher's conversion). Library path matching alone is insufficient because
// the same DLL could be listed twice with different options; library path only disambiguates
// multiple byte-identical candidates.
std::string RecoverFromWideCommandLine(const std::string& raw, std::string* note) {
    int argc = 0;
    wchar_t** argv = CommandLineToArgvW(GetCommandLineW(), &argc);
    if (argv == nullptr) return std::string();

    const std::wstring own_path = OwnModulePath();
    std::string first_match;
    std::string path_match;
    int matches = 0;
    for (int i = 1; i < argc; i++) {
        std::wstring arg = argv[i];
        const bool is_agentpath = arg.compare(0, 11, L"-agentpath:") == 0;
        const bool is_agentlib = arg.compare(0, 10, L"-agentlib:") == 0;
        if (!is_agentpath && !is_agentlib) continue;
        // HotSpot splits on the first '=': library path before '=', options after '='.
        std::wstring rest = arg.substr(is_agentpath ? 11 : 10);
        size_t eq = rest.find(L'=');
        std::wstring library = eq == std::wstring::npos ? rest : rest.substr(0, eq);
        std::wstring options = eq == std::wstring::npos ? std::wstring() : rest.substr(eq + 1);
        if (WideToBytes(CP_ACP, options) != raw) continue;
        matches++;
        std::string utf8 = WideToBytes(CP_UTF8, options);
        if (first_match.empty()) first_match = utf8;
        if (path_match.empty() && LibraryIsThisModule(library, is_agentlib, own_path)) {
            path_match = utf8;
        }
    }
    LocalFree(argv);

    if (matches == 0) return std::string();
    if (!path_match.empty()) return path_match;
    if (matches > 1) {
        *note = "Found " + std::to_string(matches) +
                " agent arguments on the command line matching the system code page bytes, "
                "none matching this module path; using the first match. Non-ASCII values such "
                "as trigger names may belong to another agent";
    }
    return first_match;
}

// Converts a UTF-8 file path back to the active ANSI code page for `fopen` / `std::ifstream`.
// Pure ASCII paths are left untouched.
void Utf8PathToNative(std::string* path) {
    if (path->empty() || CannotHaveLostAnything(*path)) return;
    if (!IsValidUtf8(*path)) return;
    std::string native = WideToBytes(CP_ACP, BytesToWide(CP_UTF8, *path));
    if (!native.empty()) *path = native;
}

#endif  // VLX_WINDOWS

std::string Trim(const std::string& s) {
    size_t begin = 0;
    size_t end = s.size();
    while (begin < end && std::isspace(static_cast<unsigned char>(s[begin]))) begin++;
    while (end > begin && std::isspace(static_cast<unsigned char>(s[end - 1]))) end--;
    return s.substr(begin, end - begin);
}

bool ParseBool(const std::string& value, bool* out) {
    if (value == "true" || value == "1" || value == "yes" || value == "on" || value.empty()) {
        *out = true;
        return true;
    }
    if (value == "false" || value == "0" || value == "no" || value == "off") {
        *out = false;
        return true;
    }
    return false;
}

// Splits a leading decimal integer from its unit suffix (e.g., "500ms" -> 500 and "ms").
bool SplitNumberAndUnit(const std::string& text, long long* number, std::string* unit) {
    if (text.empty()) return false;
    size_t pos = 0;
    while (pos < text.size() && (std::isdigit(static_cast<unsigned char>(text[pos])) != 0)) {
        pos++;
    }
    if (pos == 0) return false;
    *number = std::strtoll(text.substr(0, pos).c_str(), nullptr, 10);
    *unit = text.substr(pos);
    return true;
}

}  // namespace

bool ParseDuration(const std::string& text, int64_t* out_nanos) {
    long long number = 0;
    std::string unit;
    if (!SplitNumberAndUnit(Trim(text), &number, &unit)) return false;

    if (unit.empty() || unit == "s") {
        *out_nanos = number * 1000LL * 1000 * 1000;
    } else if (unit == "ms") {
        *out_nanos = number * 1000LL * 1000;
    } else if (unit == "us") {
        *out_nanos = number * 1000LL;
    } else if (unit == "ns") {
        *out_nanos = number;
    } else if (unit == "m") {
        *out_nanos = number * 60LL * 1000 * 1000 * 1000;
    } else if (unit == "h") {
        *out_nanos = number * 3600LL * 1000 * 1000 * 1000;
    } else {
        return false;
    }
    return true;
}

bool ParseByteSize(const std::string& text, int64_t* out_bytes) {
    long long number = 0;
    std::string unit;
    if (!SplitNumberAndUnit(Trim(text), &number, &unit)) return false;

    if (unit.empty() || unit == "b") {
        *out_bytes = number;
    } else if (unit == "k" || unit == "kb") {
        *out_bytes = number * 1024;
    } else if (unit == "m" || unit == "mb") {
        *out_bytes = number * 1024 * 1024;
    } else if (unit == "g" || unit == "gb") {
        *out_bytes = number * 1024 * 1024 * 1024;
    } else {
        return false;
    }
    return true;
}

std::string RecoverOptionsEncoding(const char* raw_options, std::string* note) {
    note->clear();
    if (raw_options == nullptr) return std::string();
#if defined(VLX_WINDOWS)
    const std::string raw(raw_options);
    if (CannotHaveLostAnything(raw)) return raw;

    const UINT code_page = GetACP();
    std::string recovered = RecoverFromWideCommandLine(raw, note);
    if (!recovered.empty()) {
        if (recovered != raw) {
            *note = "Agent options were converted through system code page " +
                    std::to_string(code_page) +
                    " before reaching the agent; recovered original text from wide command line" +
                    (note->empty() ? std::string() : ". " + *note);
        }
        return recovered;
    }
    if (IsValidUtf8(raw)) return raw;
    std::string converted = WideToBytes(CP_UTF8, BytesToWide(code_page, raw));
    if (converted.empty()) return raw;
    *note = "Agent options arrived in system code page " + std::to_string(code_page) +
            " and were converted to UTF-8; characters outside that code page were already lost";
    return converted;
#else
    return std::string(raw_options);
#endif
}

bool Options::Parse(const char* raw_options, std::string* error) {
    if (raw_options == nullptr || *raw_options == '\0') {
        return true;
    }

    std::string text = RecoverOptionsEncoding(raw_options, &encoding_note);
    std::vector<std::string> parts;
    size_t start = 0;
    while (start <= text.size()) {
        size_t comma = text.find(',', start);
        if (comma == std::string::npos) {
            parts.push_back(text.substr(start));
            break;
        }
        parts.push_back(text.substr(start, comma - start));
        start = comma + 1;
    }

    for (const std::string& raw_part : parts) {
        std::string part = Trim(raw_part);
        if (part.empty()) continue;

        std::string key;
        std::string value;
        size_t eq = part.find('=');
        if (eq == std::string::npos) {
            key = part;
        } else {
            key = Trim(part.substr(0, eq));
            value = Trim(part.substr(eq + 1));
        }

        bool ok = true;
        if (key == "output" || key == "snapshot") {
            snapshot_path = value;
        } else if (key == "host" || key == "server") {
            // Support convenient `server=host:port` shorthand as documented.
            // If the suffix after the last colon is not a valid port number, treat the whole
            // value as a host name (e.g., an unbracketed IPv6 literal).
            std::string::size_type colon = value.rfind(':');
            if (colon != std::string::npos && colon + 1 < value.size()) {
                int parsed = std::atoi(value.c_str() + colon + 1);
                if (parsed > 0 && parsed < 65536) {
                    server_host = value.substr(0, colon);
                    server_port = parsed;
                } else {
                    server_host = value;
                }
            } else {
                server_host = value;
            }
        } else if (key == "token") {
            // `token=@file` reads the token from disk so secrets do not appear in `ps`.
            if (!value.empty() && value[0] == '@') {
                std::string path = value.substr(1);
                std::ifstream in(path);
                if (!in) {
                    ok = false;
                } else {
                    std::getline(in, server_token);
                    server_token = Trim(server_token);
                }
            } else {
                server_token = value;
            }
        } else if (key == "mbeanreadonly" || key == "mbeanro") {
            ok = ParseBool(value, &mbean_read_only);
        } else if (key == "port") {
            server_port = std::atoi(value.c_str());
            ok = server_port > 0 && server_port < 65536;
        } else if (key == "cpu") {
            ok = ParseBool(value, &sample_cpu);
        } else if (key == "alloc") {
            ok = ParseBool(value, &sample_alloc);
        } else if (key == "monitors" || key == "locks") {
            ok = ParseBool(value, &record_monitors);
        } else if (key == "probes") {
            ok = ParseBool(value, &record_probes);
        } else if (key == "probestack") {
            // Both `probestack=off` and `probestack=0` disable stack capture for probe events.
            if (value == "off" || value == "false" || value == "no") {
                probe_stack_depth = 0;
                ok = true;
            } else {
                probe_stack_depth = std::atoi(value.c_str());
                ok = probe_stack_depth >= 0 && probe_stack_depth <= 256;
            }
        } else if (key == "exceptions") {
            ok = ParseBool(value, &record_exceptions);
        } else if (key == "maxexceptionspersecond") {
            max_exceptions_per_second = std::atoll(value.c_str());
            ok = max_exceptions_per_second >= 0;
        } else if (key == "maxexceptionsites") {
            max_exception_sites = std::atoll(value.c_str());
            ok = max_exception_sites >= 0;
        } else if (key == "monitorowner") {
            ok = ParseBool(value, &resolve_monitor_owner);
        } else if (key == "threadstates") {
            ok = ParseBool(value, &record_thread_states);
        } else if (key == "threadstateinterval") {
            ok = ParseDuration(value, &thread_state_interval_nanos);
        } else if (key == "telemetry") {
            ok = ParseBool(value, &record_telemetry);
        } else if (key == "heap") {
            ok = ParseBool(value, &dump_heap_on_exit);
        } else if (key == "heap.primitives" || key == "heapprimitives") {
            ok = ParseBool(value, &dump_heap_primitives);
        } else if (key == "mode") {
            // `mode=sample` is the default, accepted explicitly for command-line clarity.
            if (value == "instrument" || value == "instr") {
                instrument_mode = true;
            } else if (value == "sample" || value == "sampling") {
                instrument_mode = false;
            } else {
                ok = false;
            }
        } else if (key == "instrfilter" || key == "instrumentfilter") {
            // Store the raw filter expression verbatim; syntax validation is owned by the Java
            // instrumentation layer so filter semantics are not duplicated in two places.
            instrument_filter = value;
        } else if (key == "sampler") {
            if (value == "jvmti") {
                sampler = SamplerKind::kJvmti;
            } else if (value == "signal" || value == "async") {
                sampler = SamplerKind::kSignal;
            } else {
                ok = false;
            }
        } else if (key == "interval") {
            ok = ParseDuration(value, &sample_interval_nanos);
        } else if (key == "allocinterval") {
            ok = ParseByteSize(value, &alloc_sampling_bytes);
        } else if (key == "telemetryinterval") {
            ok = ParseDuration(value, &telemetry_interval_nanos);
        } else if (key == "maxdepth") {
            max_stack_depth = std::atoi(value.c_str());
            ok = max_stack_depth > 0 && max_stack_depth <= 2048;
        } else if (key == "duration") {
            ok = ParseDuration(value, &duration_nanos);
        } else if (key == "delay") {
            ok = ParseDuration(value, &delay_nanos);
        } else if (key == "buffer") {
            ok = ParseByteSize(value, &buffer_bytes);
        } else if (key == "maxevents") {
            // Plain decimal count without k/m suffixes to avoid 10^6 vs 2^20 ambiguity.
            max_events = std::strtoll(value.c_str(), nullptr, 10);
            ok = !value.empty() && max_events >= 0;
        } else if (key == "maxeventbytes") {
            ok = ParseByteSize(value, &max_event_bytes);
        } else if (key == "maxvthreads") {
            max_virtual_threads = std::strtoll(value.c_str(), nullptr, 10);
            ok = !value.empty() && max_virtual_threads >= 0;
        } else if (key == "vthreadmount") {
            ok = ParseBool(value, &track_virtual_mounts);
        } else if (key == "triggers" || key == "triggerfile") {
            trigger_file = value;
        } else if (key == "trigger") {
            // Multiple `trigger=` entries may be specified (one trigger per entry).
            // Note that inline trigger specs must use `;` and `|` delimiters rather than `,`,
            // because agent options themselves are split on commas first.
            inline_triggers.push_back(value);
        } else if (key == "log") {
            log_level = value;
        } else {
            *error = "Unknown option: " + key;
            return false;
        }

        if (!ok) {
            *error = "Invalid value for option " + key + ": " + value;
            return false;
        }
    }

#if defined(VLX_WINDOWS)
    // Convert file paths back to the system ANSI code page before opening files (see `Options::Parse` doc).
    Utf8PathToNative(&snapshot_path);
    Utf8PathToNative(&trigger_file);
#endif

    // Assemble triggers after parsing all options so ordering between `triggers=` and `trigger=`
    // on the command line does not matter: file triggers always precede inline triggers.
    if (!trigger_file.empty()) {
        if (!LoadTriggerConfigFile(trigger_file, &triggers, error)) return false;
    }
    for (const std::string& spec : inline_triggers) {
        TriggerDefinition trigger;
        if (!ParseInlineTrigger(spec, &trigger, error)) {
            *error = "Invalid inline trigger: " + *error + " (spec: " + spec + ")";
            return false;
        }
        triggers.triggers.push_back(std::move(trigger));
    }

#if defined(VLX_WINDOWS)
    // Also convert paths inside trigger actions back to the system ANSI code page so both file
    // and inline triggers follow the same Windows path encoding convention.
    for (TriggerDefinition& trigger : triggers.triggers) {
        for (TriggerAction& action : trigger.actions) {
            switch (action.kind) {
                case TriggerActionKind::kSaveSnapshot:
                case TriggerActionKind::kThreadDump:
                case TriggerActionKind::kMonitorDump:
                    Utf8PathToNative(&action.text);
                    break;
                default:
                    break;
            }
        }
    }
#endif
    return true;
}

bool Options::Validate(std::string* error) const {
    // A trigger with a `saveSnapshot` action provides a valid output sink even without `output=`
    // (on-demand snapshot saving on threshold breach is a standard production setup).
    if (snapshot_path.empty() && server_host.empty() && !triggers.HasSnapshotAction()) {
        *error = "Neither output= nor host= was specified, and no trigger has a save-snapshot "
                 "action; collected data has no destination";
        return false;
    }
    if (!ValidateTriggerConfig(triggers, error)) {
        return false;
    }
    // Reject `instrfilter=` without `mode=instrument` early: forgetting `mode=instrument`
    // otherwise produces an empty Call Tree indistinguishable from a non-matching filter.
    if (!instrument_filter.empty() && !instrument_mode) {
        *error = "instrfilter= was specified without mode=instrument; instrumentation is "
                 "disabled and this filter has no effect";
        return false;
    }
    if (sample_interval_nanos < 100000) {
        *error = "Sampling interval below 0.1 ms causes excessive overhead";
        return false;
    }
    // Polling faster than 1 ms spends excessive target time querying thread states without
    // adding meaningful resolution beyond CPU sampling.
    if (thread_state_interval_nanos != 0 && thread_state_interval_nanos < 1000000) {
        *error = "threadstateinterval below 1 ms makes polling overhead excessive";
        return false;
    }
    if (buffer_bytes < 1024 * 1024) {
        *error = "Buffer size below 1 MB causes heavy event loss";
        return false;
    }
    // Retaining fewer than 1,000 events or 64 KB triggers constant table trimming and leaves
    // too little data for analysis.
    if (max_events > 0 && max_events < 1000) {
        *error = "maxevents below 1000 retains too few events for meaningful analysis";
        return false;
    }
    if (max_event_bytes > 0 && max_event_bytes < 64 * 1024) {
        *error = "maxeventbytes below 64 KB retains too few events for meaningful analysis";
        return false;
    }
#if !defined(VLX_UNIX)
    if (sampler == SamplerKind::kSignal) {
        *error = "Signal sampling is only supported on Linux and macOS; use sampler=jvmti on "
                 "this platform";
        return false;
    }
#endif
    return true;
}

std::string Options::Describe() const {
    std::string s;
    s += "mode=";
    s += (instrument_mode ? "instrument" : "sampling");
    if (instrument_mode) {
        s += "(filter=" + (instrument_filter.empty() ? std::string("default") : instrument_filter) + ")";
    }
    s += " sampler=";
    s += (sampler == SamplerKind::kSignal ? "signal" : "jvmti");
    s += " interval=" + std::to_string(sample_interval_nanos / 1000000) + "ms";
    s += " cpu=" + std::string(sample_cpu ? "on" : "off");
    s += " alloc=" + std::string(sample_alloc ? "on" : "off");
    s += " monitors=" + std::string(record_monitors ? "on" : "off");
    if (record_monitors) {
        s += "(owner=" + std::string(resolve_monitor_owner ? "on" : "off") + ")";
    }
    s += " threadStates=";
    if (!record_thread_states) {
        s += "off";
    } else if (thread_state_interval_nanos > 0) {
        s += "on/poll=" + std::to_string(thread_state_interval_nanos / 1000000) + "ms";
    } else {
        s += "on/events-only";
    }
    s += " probes=" + std::string(record_probes ? "on" : "off");
    if (record_probes) {
        s += "(stack=" + (probe_stack_depth > 0 ? std::to_string(probe_stack_depth) + "frames"
                                                : std::string("off")) + ")";
    }
    s += " exceptions=" + std::string(record_exceptions ? "on" : "off");
    if (record_exceptions) {
        s += "(maxPerSec=" + (max_exceptions_per_second > 0
                              ? std::to_string(max_exceptions_per_second)
                              : std::string("unlimited")) + ")";
    }
    s += " telemetry=" + std::string(record_telemetry ? "on" : "off");
    s += " heap=" + std::string(dump_heap_on_exit ? "on-exit" : "off");
    if (dump_heap_on_exit) {
        s += "(primitives=" + std::string(dump_heap_primitives ? "on" : "off") + ")";
    }
    s += " maxEvents=" + (max_events > 0 ? std::to_string(max_events) : std::string("unlimited"));
    s += "/" + (max_event_bytes > 0 ? std::to_string(max_event_bytes / (1024 * 1024)) + "MB"
                                    : std::string("unlimited"));
    s += " maxVThreads=" +
         (max_virtual_threads > 0 ? std::to_string(max_virtual_threads) : std::string("unlimited"));
    s += " vthreadMount=" + std::string(track_virtual_mounts ? "on" : "off");
    if (!triggers.empty()) {
        s += " triggers=" + std::to_string(triggers.triggers.size());
    }
    if (!snapshot_path.empty()) s += " output=" + snapshot_path;
    if (!server_host.empty()) {
        s += " server=" + server_host + ":" + std::to_string(server_port);
    }
    return s;
}

}  // namespace vlx
