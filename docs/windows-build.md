# Building the Native Agent on Windows

- Created: 2026-08-20 17:50

- Updated: 2026-12-27 17:10

This document explains how to build `vlx-agent-native` as a native DLL on Windows and why it must be built this way. All three platforms share the same top-level command (`./build.sh native`); on Windows, the build script handles the extra MSVC toolchain setup automatically.

## Bottom Line

The output must be a **native Windows DLL compiled with MSVC**, not a Cygwin or MinGW artifact. The Windows JVM loads the library into its process via `-agentpath:`, so the C runtime and calling conventions must match. A DLL compiled with Cygwin GCC depends on `cygwin1.dll` and its POSIX emulation layer and cannot be loaded by a native Windows JVM.

## Prerequisites

- Visual Studio 2022 (Community edition is sufficient) with the **"Desktop development with C++"** workload installed.
- A JDK (not a JRE) — required for `include/jvmti.h`.
- CMake and Ninja — both are bundled with Visual Studio 2022 under `Common7\IDE\CommonExtensions\Microsoft\CMake\` and do not need to be installed separately.

You do not need to install zlib separately. If CMake cannot find zlib on the system, the build fetches zlib from source and compiles it alongside the agent (verified with MSVC). For offline machines, place the zlib source tree locally and pass `-DFETCHCONTENT_SOURCE_DIR_VLXZLIB=<source-dir>` during configuration.

## How to Build

From the repository root in Cygwin, MSYS2, or Git Bash, run:

```bash
./build.sh native
```

The build produces `dist\vlxagent.dll`. Verify that it exports the three JVMTI entry points:

```bat
dumpbin /exports dist\vlxagent.dll
```

You should see `Agent_OnLoad`, `Agent_OnAttach`, and `Agent_OnUnload`. If any of them is missing, the DLL was not built correctly.

## What `build.sh` Does Under the Hood

When `build.sh` detects Windows, it follows a dedicated build path:

- **Locates `vcvars64.bat`.** MSVC compiler paths, headers, and libraries are configured through this batch script; without it, `cl.exe` cannot even locate `stdio.h`. The script queries `vswhere.exe` (Visual Studio's official locator) first and falls back to common installation paths. To override a non-standard installation path, set `VLX_VCVARS`.
- **Locates Visual Studio's CMake and Ninja.** Uses the copies bundled under `Common7\IDE\CommonExtensions\Microsoft\CMake\`. Do not use CMake from Cygwin's package manager — it targets Cygwin GCC and produces binaries the JVM cannot load.
- **Executes `vcvars64.bat` and CMake in a single batch script.** `vcvars64.bat` only modifies environment variables inside its own `cmd.exe` process; calling it directly from Bash discards the environment as soon as it exits. Writing both the `call` and the CMake/Ninja commands into one `.bat` file executed by `cmd.exe` preserves the toolchain environment across steps.
- **Uses a separate build directory (`vlx-agent-native/build-win`).** Windows and Unix CMake caches are incompatible and must not share `vlx-agent-native/build`.
- **Normalizes `JAVA_HOME`.** On Windows, `JAVA_HOME` is typically a Windows path such as `C:\Program Files\Zulu\zulu-21`. The script converts it via `cygpath` when running under Cygwin/MSYS2. If `JAVA_HOME` is unset, the script searches common installation directories (Zulu, Java, Eclipse Adoptium) for a JDK containing `include/jvmti.h`.

## Running the Agent

```bat
java -agentpath:"<absolute-path>\dist\vlxagent.dll=output=<absolute-path>\demo.vlx,heap=true,duration=8s" ^
     -cp out DemoApp 10
```

When invoking `java` from a Cygwin shell, pass standard Windows paths (such as `D:\...`) to `-agentpath:`; the Windows JVM cannot interpret `/cygdrive/d/...` paths.

## Platform Differences on Windows

### JVMTI-Only CPU Sampling

Windows does not compile `sampler_signal.cpp`, and `sampler` defaults to `jvmti`.

When HotSpot provides the `GetVirtualThread` and `GetCarrierThread` extensions, the sampler iterates platform threads and captures stacks via single-thread `GetThreadListStackTraces` targeted handshakes (so counted loops without method calls cannot be assumed unreachable). When `vthreadmount` tracking is enabled and installed, a sample is attributed to a virtual thread only if the virtual thread remains in the same mount on the same carrier and runnable before and after stack capture; when tracking is disabled, business stacks are attributed to the carrier thread. If the extensions are unavailable, the sampler falls back to standard platform-thread stack capture; availability of the mount ledger alone does not imply virtual thread CPU stack attribution is available.

Recognized native waits such as `Reference.waitForReferencePendingList` remain in `WAITING` state and are excluded from `RUNNABLE` hot spots. Sample weights represent bounded observation intervals rather than measured thread CPU time, and safepoint bias remains `safepointBias=possible`, meaning hot spot line attribution may shift toward safepoints. The sampler does not enumerate unmounted virtual threads or provide wall-clock sampling for them.

### Temporary Spill Files in `%TEMP%`

When heap traversal encounters more reference edges than fit in memory, edges spill to temporary files. On Unix, the file is unlinked immediately after opening; on Windows, the agent opens it with `FILE_FLAG_DELETE_ON_CLOSE` so the OS reclaims the file as soon as the handle closes, leaving no orphan files even after a crash. The spill directory is resolved in order: `VLX_TMPDIR`, `TMPDIR`, `TEMP`, `TMP`, and finally the current working directory.

### Console UTF-8 Output

Garbled non-ASCII output in a Windows terminal is a console codepage issue rather than an agent defect. Switch the console to UTF-8 with:

```bat
chcp 65001
```

## Compiler Flag Mapping

`CMakeLists.txt` branches compiler options at the top level because MSVC rejects GCC/Clang flags such as `-Wall -Wextra` with `D8021: invalid numeric argument`:

| GCC / Clang | MSVC | Purpose |
| --- | --- | --- |
| `-Wall -Wextra` | `/W4` | Enable standard warnings |
| `-Wno-unused-parameter` | `/wd4100` | Ignore unused function parameters |
| `-O2` | `/O2` | Optimize |
| `-g` | `/Zi` | Emit debug symbols |
| `-fno-omit-frame-pointer` | `/Oy-` | Preserve frame pointers |

A small number of platform-specific constructs are isolated under `#ifdef` guards without altering the Unix code path:

- `__attribute__((format(printf)))` — empty macro on MSVC
- `__thread` — `__declspec(thread)` on MSVC
- `getpid` — `_getpid` from `<process.h>` on MSVC
- POSIX file I/O in `heap_spill.cpp` — Win32 `CreateFileA` with `OVERLAPPED` offsets for `ReadFile`/`WriteFile`

## Windows CI and Verification Environment Notes

### Reference Toolchain Layout (Windows 10 x64)

| Tool | Reference Configuration |
| --- | --- |
| Shell | Cygwin Bash (`Cygwin 3.6.0 x86_64`) |
| MSVC | Visual Studio 2022 Community (`vcvars64.bat`) |
| JDK | Zulu JDK 21 (`21.0.9`) |
| Maven | Apache Maven `3.9.16` |
| Node.js | Node `24.20.0` |
| Python | Native Windows Python `3.14.6` |

Key environment and integration considerations verified on Windows x64:

- **PATH boundaries between native Windows and Cygwin.** CI runners require native Windows `PATH` entries for Bash, Node.js, Git, and Python at startup, while the job toolchain `PATH` and `JAVA_HOME` use Cygwin-converted paths including JDK `bin`, Maven `bin`, and `System32`. Do not assume `pnpm`, `python3`, or `nm` are on the default system `PATH`.
- **Encoding and line endings.** Native Windows Python invoked from Cygwin should standardize on UTF-8 and LF line endings so CRLF characters do not corrupt parsed paths or locale settings.
- **Process creation flags for headless runners.** Launching Node.js and Git subprocesses with `CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP` avoids `0xc0000142` DLL initialization failures seen under non-interactive Windows runners.
- **JNI export verification and signal audit applicability.** Verify native exports with MSVC `dumpbin` rather than POSIX `nm`. POSIX signal-path auditing does not apply on Windows because `sampler_signal.cpp` is excluded from the Windows build; verification confirms the JVMTI path instead.
- **Isolated Maven repositories.** Set `VLX_MAVEN_REPO` to a task-local repository so parallel builds and example installations do not overwrite shared SNAPSHOT artifacts.
- **CI artifact path normalization.** Some self-hosted CI artifact APIs (for example, Gitea 1.20.4) expect POSIX forward-slash relative paths (`PathJoinRel`) and return HTTP 500 on Windows backslashes; normalizing upload item paths to POSIX separators resolves this. See the [Gitea 1.20.4 artifact router](https://github.com/go-gitea/gitea/blob/v1.20.4/routers/api/actions/artifacts.go) and [path helper](https://github.com/go-gitea/gitea/blob/v1.20.4/modules/util/path.go).
- **ACL permission verification.** On Windows, POSIX-emulated `chmod` mode bits (such as `0666`) are not valid security evidence. Token and configuration file checks (such as Call Tracer token verification) must inspect the actual Windows owner, SID, and DACL.

### Interactive Desktop Requirement for SWT Tests

SWT UI tests require a real interactive desktop session (`Session ID > 0` and window station `WinSta0`). Non-interactive SSH service sessions run in Session 0 and cannot substitute for a real `Display` event loop. On Windows, automated SWT verification schedules an isolated per-run task in the logged-in user's interactive session, enforces bounded timeouts (60 s per JVM, 180 s per interactive task), and confirms cleanup of the scheduled task afterward.

### Graceful Exit Snapshots and Kotlin Incremental Compilation

- **Exit snapshots.** Forceful process termination on Windows (`TerminateProcess`) bypasses JVM shutdown hooks and prevents exit snapshots from being written. Tests verifying exit snapshots must wait for the target JVM to exit naturally (or use `--exit-on-stdin-eof` for `vlx-server`) rather than sending a hard kill.
- **Kotlin incremental compilation.** Maven `3.9.16` selects `maven-compiler-plugin:3.15.0` for standalone Kotlin modules. With Kotlin `2.3.21`, `kotlinx-coroutines` `1.11.0`, and `kotlin.compiler.incremental=true`, repeated builds without source changes preserve all compiled `.class` hashes, timestamps, and incremental cache entries on Windows.
