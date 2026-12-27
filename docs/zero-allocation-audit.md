# Zero-Allocation Audit of the Sampling Path

Created: 2026-09-02 21:50

Updated: 2026-12-27 17:14

This document answers one question: **in the signal handler and instrumentation runtime, is every call allocation-free, lock-free, and non-blocking?**

The three hot-path rules—no exceptions, no object allocations, no locks—previously lived only in source comments. Comments do not stop regressions, and comments themselves can be wrong (Section 5 documents one: a comment claimed macOS never lazily allocates TLS, when in fact it does). This audit does two things: inspects every reachable call and records the evidence, then locks the findings into automated checks.

**Every conclusion below cites its evidence: either the standard specification text or actual disassembled machine instructions from the compiled binary.** Where something could not be verified directly, this document states that explicitly rather than guessing.

## 0. Audit Environment

| Item | Value |
|---|---|
| Operating system | macOS 26.5.1 |
| Architecture | arm64 |
| JDK | OpenJDK 21.0.10 (Homebrew) |
| Disassembly tools | Xcode `llvm-objdump` (Apple LLVM 17.0.0), `otool`, `lldb` |
| Standard reference | POSIX.1-2017 (IEEE Std 1003.1-2017) XSH 2.4.3 Signal Actions |

**The Linux side has not been audited by binary disassembly on hardware** (except for the `JavaVM::GetEnv` deadlock reproduction and `syscall(SYS_gettid)` check noted in Sections 4.7 and 4.11). Every Linux-specific conclusion without hardware verification is backed only by standard specifications or source inspection and is explicitly marked as such. Section 8 describes what is needed to lock down Linux as well.

## 1. Summary

On the signal-handler path there are no intentional allocations, locks, or blocking calls, but **the audit uncovered three issues—two now fixed, and one understood but outside this project's control**:

1. **Fixed**: On macOS, the first access to a thread-local variable inside the signal handler calls `malloc`. The `tls_model("initial-exec")` attribute in source has no effect on Darwin, and the comment claiming "verified zero `tlv_get_addr` calls on macOS" was wrong. See Section 5.
2. **Understood, unfixable here**: `AsyncGetCallTrace` itself acquires an internal HotSpot lock under ZGC and Shenandoah. That code lives inside HotSpot (`libjvm`). See Section 4.10.
3. **Fixed (added 2026-10-18)**: The signal handler previously called `GetEnv` on any thread without a cached `JNIEnv`. On newly created threads this can call `malloc`, and was observed deadlocking the JVM on Linux. `GetEnv` is now restricted to threads that already existed prior to attach. See Section 4.7.

On the instrumentation runtime path, the hottest entry points are allocation-free in steady state, and two deliberate allocations (call-tree growth) amortize toward zero per call. **Several other channels do allocate**, and Section 6 lists each one explicitly.

## 2. Audit Scope

**Signal handler** (`vlx-agent-native/src/sampler_signal.cpp`), three entry points:

| Entry point | When it runs | Where it is installed |
|---|---|---|
| `SignalHandler` | Every `SIGPROF` | `sigaction(SIGPROF, ...)` |
| `CrashHandler` | Every `SIGSEGV` / `SIGBUS` | `sigaction(SIGSEGV/SIGBUS, ...)` |
| `MachRecoveryEntry` | When Mach exception handling catches a fault | The kernel redirects the faulting thread's PC here directly |

Nine internal library functions are reachable from these three entry points: the three above, plus `ProtectedCallTrace`, `ClassifyFault`, `ThreadRegistry::CurrentUnsafe`, and the three Mach guard helpers (`MachGuardEnterWindow`, `MachGuardLeaveWindow`, `MachGuardFaultAddress`). `SampleCurrentThread`, `AcquireSlot`, `RearmAltStack`, `ChainToPrevious`, `MaybeInjectFault`, and `ClassifyFaultAddress` are inlined into those functions by the compiler; they do not appear in the symbol table, though their code is executed.

**Instrumentation runtime** (`vlx-agent-java` and `vlx-agent-boot`), covering the methods actually invoked by instrumented bytecode. Section 6 lists all four injection channels.

## 3. Methodology

Instead of trusting comments, we inspected the compiled binary directly:

1. `nm -a` locates the three entry-point symbols (they are local symbols inside an anonymous namespace).
2. `llvm-objdump -d --disassemble-symbols=` disassembles each reachable function and extracts call edges.
3. **Both direct calls (`bl`) and tail calls (`b` targeting another function or stub) must be followed.** Following only `bl` misses real calls: `ThreadRegistry::CurrentUnsafe` calls `pthread_getspecific` and `CrashHandler` calls `sigaction` via tail calls. The first prototype script missed tail calls and failed to report either external symbol.
4. `otool -Iv` maps each `__stubs` entry address to its imported symbol name.
5. Each external symbol is then checked individually: first against the POSIX.1-2017 XSH 2.4.3 async-signal-safe table; if absent, its platform implementation is disassembled with `lldb` to verify what it actually does.

This workflow is automated in `tools/signal_path_scan.py` and runs on every integration verification pass.

## 4. Signal Handler: Per-Call Findings

Nine external calls are reachable from the three entry points, plus four opaque indirect call sites grouped into three categories: two in `CrashHandler` (chaining to the previous signal handler along two branches), one in `SignalHandler` (JNI `GetEnv`), and one in `ProtectedCallTrace` (`AsyncGetCallTrace` itself).

### 4.1 Summary Table

| Call | In POSIX list? | Verdict | Evidence |
|---|---|---|---|
| `clock_gettime` | Yes | Safe | Listed in POSIX; local disassembly in 4.2 |
| `memcpy` / `memset` | Yes | Safe | Listed in POSIX; compiled into direct load/store instructions here and absent from the symbol table |
| `siglongjmp` | Yes | Safe | Listed in POSIX; local disassembly in 4.4 |
| `sigaction` | Yes | Safe | Listed in POSIX; used only on the signal-chaining path |
| `pthread_self` | Yes | Safe | Listed in POSIX |
| `sigsetjmp` | **No** | Safe | Local disassembly in 4.4 |
| `pthread_getspecific` | **No** | Safe | Local disassembly in 4.3 |
| `sigaltstack` | **No** | Safe | Local disassembly in 4.5 |
| `pthread_get_stackaddr_np` / `pthread_get_stacksize_np` | **No** (Darwin extension) | Safe | See 4.6 |
| `pthread_threadid_np` (macOS) / `syscall(SYS_gettid)` (Linux) | **No** | Safe | Local disassembly in 4.11 |
| (indirect) `JavaVM::GetEnv` | N/A | **Observed deadlocking; narrowed to pre-attach threads** | See 4.7 |
| (indirect) Chain to previous signal handler | N/A | Safe | See 4.8 |
| (indirect) `AsyncGetCallTrace` | N/A | **Known risk** | See 4.9, 4.10 |
| (non-call) Thread-local variable access | N/A | **Previously allocated; fixed** | See Section 5 |

The full POSIX async-signal-safe function table comes from The Open Group's POSIX.1-2017 online specification (`pubs.opengroup.org/onlinepubs/9699919799/functions/V2_chap02.html`, Section 2.4.3).

One pitfall worth noting: **do not rely on the table in macOS `man 3 sigaction`.** It still prints the POSIX.1-1990 list (~50 functions), which omits `clock_gettime`, `memcpy`, and `siglongjmp`. Checking against that man page flags nearly every call in this codebase as unsafe. Use the POSIX.1-2017 table instead.

### 4.2 `clock_gettime`

**Verdict**: Safe. Listed in POSIX.1-2017, and the local implementation has neither locks nor allocations.

**Evidence** (`lldb` disassembly of `clock_gettime` in `libsystem_c.dylib`): the entry dispatches by clock ID. This project uses `CLOCK_MONOTONIC` (ID 6 on Darwin), which takes this path:

```
clock_gettime+120: cmp  w0, #0x6
clock_gettime+124: b.eq clock_gettime+276
clock_gettime+292: bl   _mach_boottime_usec
...
clock_gettime+60:  bl   gettimeofday
```

`_mach_boottime_usec` calls `mach_boottime_usec`, which is four instructions:

```
mach_boottime_usec+0:  mov x8, #0xfffff0000
mach_boottime_usec+4:  movk x8, #0xc0a0
mach_boottime_usec+8:  ldr  x0, [x8]
mach_boottime_usec+12: ret
```

It reads a single word from a fixed absolute address—the kernel-mapped shared commpage—without a syscall.

`gettimeofday` tries `__commpage_gettimeofday` first and falls back to the real `__gettimeofday` syscall only on a non-zero return:

```
gettimeofday+52: bl  symbol stub for: __commpage_gettimeofday
gettimeofday+56: cbz w0, gettimeofday+76        ; skip the next two instructions on success
gettimeofday+68: bl  symbol stub for: __gettimeofday
```

**Both paths are safe**: the fast path reads the commpage, and the fallback triggers a single reentrant syscall when the consistency check fails. Neither path acquires locks or allocates memory.

As a side note unrelated to safety: Darwin computes `CLOCK_MONOTONIC` from `gettimeofday` minus boot time, rather than directly reading `mach_absolute_time`.

### 4.3 `pthread_getspecific`

**Verdict**: Safe, even though it is not in the POSIX async-signal-safe table.

`ThreadRegistry::CurrentUnsafe()` uses it to fetch the current thread's sampling state. Comments in `thread_registry.cpp` explain why `__thread` cannot be used here (dynamic TLS in a `dlopen`-loaded library calls `malloc`), so it uses a pthread TSD slot instead. However, `pthread_getspecific` itself had to be checked because POSIX.1-2017 does **not** list it.

**Evidence** (`lldb` disassembly of `pthread_getspecific` in `libsystem_pthread.dylib`—three instructions total):

```
pthread_getspecific+0: mrs x8, TPIDRRO_EL0
pthread_getspecific+4: ldr x0, [x8, x0, lsl #3]
pthread_getspecific+8: ret
```

It reads the thread pointer register and loads one word indexed by the key. No calls, no branches, no locks, no allocations. The standard does not guarantee this, but on macOS arm64 it is strictly safe.

**Linux unverified on hardware.** In glibc, `pthread_getspecific` uses direct indexing for the first 32 keys and a two-level array above that; this project creates only two keys, which land in the first bucket. This is based on source inspection only.

### 4.4 `sigsetjmp` / `siglongjmp`

**Verdict**: Safe.

`siglongjmp` is in the POSIX list; `sigsetjmp` is not. The POSIX list answers what can be called *from* a signal handler, and `setjmp` is normally called outside one; this project calls `sigsetjmp` *inside* the handler, so it had to be checked separately.

**Evidence** (`lldb` disassembly of `libsystem_platform.dylib`):

```
sigsetjmp+0: str  w1, [x0, #0xb8]     ; store savemask in jmp_buf
sigsetjmp+4: cbnz w1, setjmp          ; non-zero savemask -> setjmp
sigsetjmp+8: b    _setjmp             ; zero savemask -> _setjmp

siglongjmp+0: ldr  w8, [x0, #0xb8]
siglongjmp+4: cbnz w8, longjmp
siglongjmp+8: b    _longjmp
```

`_setjmp` and `_longjmp` only save/restore registers with no syscalls. On macOS this project passes `savemask = 0` (`sampler_signal.cpp` contains a full comment explaining that passing `1` on macOS pins `SIGPROF` to a single thread), so it strictly executes `_setjmp` / `_longjmp`.

**On Linux we pass `savemask = 1`**, which enters `setjmp` and issues a `sigprocmask` syscall. Syscalls neither lock in userspace nor allocate, so safety is unaffected at the cost of one kernel trap. This conclusion is based on source inspection only.

### 4.5 `sigaltstack`

**Verdict**: Safe, even though it is not in the POSIX table.

It runs only after a recovery jump actually occurred (`RearmAltStack`), not on every sample.

**Evidence** (`lldb` disassembly of `libsystem_c.dylib`): after validating arguments, it tail-calls the `__sigaltstack` syscall directly with nothing else in between:

```
sigaltstack+64: b symbol stub for: __sigaltstack
```

The syscall is reentrant, lock-free, and allocation-free.

### 4.6 `pthread_get_stackaddr_np` / `pthread_get_stacksize_np`

**Verdict**: Safe. Both are Darwin extensions and absent from POSIX tables.

They are called only on macOS to query the current thread's stack bounds for Mach exception guarding. Source comments state that they only read fields out of the pthread struct without syscalls or locks. This audit **did not individually disassemble these two functions**—they are called only by `ProtectedCallTrace` and are pinned in the scan script's allowlist so any replacement will be flagged. Stronger proof requires disassembling both; at present the evidence is source comments only, recorded transparently here.

### 4.7 `JavaVM::GetEnv` (Indirect Call)

**Verdict**: **Allocates and was observed deadlocking the JVM.** As of 2026-10-18, it is called only for threads that existed prior to agent attach.

An earlier assumption stated that "in HotSpot this only reads thread-local storage without locking or allocating," noted at the time as unverified source recollection. That assumption was wrong: `libjvm` is also a shared library, so the **first** access to its thread-local variables on a given thread invokes `__tls_get_addr`, which calls `malloc` to allocate storage (the same mechanism as macOS in Section 5). Previously, the signal handler called `GetEnv` for *any* thread without a cached `JNIEnv`, including brand-new threads that had not yet reached `ThreadStart`.

**Observed failure** (Linux x86_64, glibc 2.35, OpenJDK 21, `-agentpath` startup attach, thread-churn workload): a CI target wrapped in `timeout 120` hung for 9 hours and ignored `SIGTERM`. Symbolized `gdb` backtraces showed:

```
#0  futex_wait (... futex_word=<main_arena>)
#2  tcache_init ()
#4  __GI___libc_malloc (bytes=96)
#6  allocate_dtv_entry ()
#9  __tls_get_addr ()
#10 jni_GetEnv () from libjvm.so
#12 vlx::(anonymous namespace)::SampleCurrentThread
#13 vlx::(anonymous namespace)::SignalHandler
#14 <signal handler called>
#15 _int_malloc (av=<main_arena>, bytes=640)
#16 tcache_init ()
#19 __GI___libc_realloc (oldmem=0x0, bytes=32)
#20 __pthread_getattr_np ()
#23 Thread::record_stack_base_and_size() from libjvm.so
#24 thread_native_entry(Thread*) from libjvm.so
```

The new thread was allocating inside `thread_native_entry` while holding `main_arena`'s lock when `SIGPROF` arrived. `GetEnv` inside the signal handler then attempted to `malloc` from the same arena, self-deadlocking the thread. The spawning thread waited in `JVM_StartThread` while holding `Threads_lock`; the VM thread needed `Threads_lock` to reach a safepoint; the entire JVM froze and even dynamic attach could not connect.

**Fix**: Only threads that existed before attach need `GetEnv` (because they never fired `ThreadStart`), and those threads have already executed Java code so `libjvm`'s TLS is already initialized—querying `GetEnv` is a pure lookup. Before starting the sampler, `Agent_OnAttach` snapshots all current kernel thread IDs (reading `/proc/self/task` on Linux, or `task_threads` + `THREAD_IDENTIFIER_INFO` on macOS) into a sorted fixed-capacity array. The signal handler retrieves the current thread ID (see 4.11) and binary-searches the snapshot; it calls `GetEnv` only on a match. Any other thread without a cached `JNIEnv` simply skips the sample until `ThreadStart` registers it. Under `-agentpath` startup loading, the snapshot is empty and the signal handler never calls `GetEnv`.

**Before/after verification** (same Linux x86_64 machine, 1 ms sampling interval, main thread burning CPU while another thread continuously spawns short-lived threads, 20 s per round, >60 s exit counted as hang): the pre-fix agent hung in 6 of 6 rounds after creating only 188 to 2,767 threads; the fixed agent exited cleanly in 6 of 6 rounds while creating 73,000 to 97,000 threads per round and producing normal CPU samples in the snapshot. This workload is now an automated regression check (`examples/ThreadChurnApp.java` + `tools/thread_churn_signal_check.py`).

Trade-off: new threads are not sampled during the brief window between OS creation and `ThreadStart`; if more than 16,384 threads already exist before attach, threads beyond the cap wait until `ThreadStart` (a warning is logged).

**Remaining risk**: pure native threads created via `pthread_create` by another library before attach that never touched `libjvm`'s TLS are included in the pre-attach ID snapshot and could still allocate if `GetEnv` is called on them. Such threads rarely receive profiling signals, and this edge case is not yet excluded.

Disassembly shows the call as a vtable dispatch (`ldr x8, [x0]; ldr x8, [x8, #0x30]; blr x8`, where offset `0x30` is `GetEnv` in `JNIInvokeInterface_`), which cannot be followed statically, so the scan script still accounts for it as one expected indirect call.

### 4.8 Chaining to Previous Signal Handler (Indirect Call)

**Verdict**: Safe, as it delegates outside our code.

When `CrashHandler` determines that a `SIGSEGV` or `SIGBUS` did not originate from our stack walk, it forwards the signal unchanged to the previously installed handler (typically HotSpot's). Disassembly shows two `br x3` tail calls. Whatever that handler does is outside this audit's scope; failing to chain would break HotSpot's implicit null checks, safepoint polls, and stack-overflow detection.

### 4.9 `AsyncGetCallTrace`: What We Found

`g_asgct` is a function pointer resolved via `dlsym`, appearing as `blr x8` in disassembly. To inspect it, we walked the JVM side directly: disassembling `_AsyncGetCallTrace` in `libjvm.dylib` and following direct calls six levels deep, reaching 70 symbols.

This was a one-off investigation outside `tools/`; the starting command for reproduction is:

```
llvm-objdump -d --disassemble-symbols=_AsyncGetCallTrace $JAVA_HOME/lib/server/libjvm.dylib
```

Findings fall into three categories:

**1. Looks dangerous statically, but guarded at runtime.** `os::current_thread_enable_wx` appears along `CompiledMethod::find_pc_desc -> PcDescContainer::find_pc_desc_internal -> PcDescCache::add_pc_desc`. Disassembling `find_pc_desc_internal` shows two instructions immediately before calling `add_pc_desc`:

```
6212dc: bl   __ZN6Thread16current_in_asgctEv
6212e0: tbnz w0, #0x0, <early return>
```

`AsyncGetCallTrace` sets the current thread's `_in_asgct` flag immediately upon entry (`2c77e0: strb w9, [x20, #0x36c]`), so this branch is never taken during ASGCT. **Static reachability does not imply runtime reachability**, and this is the clearest example in the audit.

**2. A genuinely reachable lock**, detailed in Section 4.10.

**3. Opaque indirect calls**: several virtual calls exist in the reachable subgraph (`frame::safe_for_sender`, `vframeStreamCommon::fill_from_frame`, etc.). We did not trace deeper into HotSpot's stack-walking internals, as the effort outweighs the return.

### 4.10 `AsyncGetCallTrace` Acquires a HotSpot Lock

**This is the one signal-path risk uncovered by the audit that cannot be fixed in our codebase.**

Call chain (every edge is a direct call in disassembly):

```
_AsyncGetCallTrace
 -> forte_fill_call_trace_given_top
 -> StackWatermarkSet::on_iteration
 -> StackWatermark::process_one
 -> Mutex::lock_without_safepoint_check
```

In `StackWatermark::process_one`, acquiring the mutex is the very first action, with no guard in front of it:

```
726c14 <StackWatermark::process_one>:
  726c24: add x0, x0, #0x30
  726c28: bl  <Mutex::lock_without_safepoint_check>
```

`on_iteration` does have several gates: whether the VM is already reporting a fatal error, whether the thread has a watermark set installed, `processing_started()`, `processing_completed_acquire()`, and whether the watermark is below the current frame. **The decisive gate is whether a watermark set is installed**:

```
7276cc: ldr x20, [x20, #0x560]        ; JavaThread::_stack_watermark_set
7276d0: cbz x20, <early return>
```

Searching the entire `libjvm.dylib` disassembly for callers that install watermarks yields only three—all GC thread-attach hooks:

```
StackWatermarkSet::add_watermark  <- ZBarrierSet::on_thread_attach
ShenandoahStackWatermark          <- ShenandoahBarrierSet::on_thread_attach
XStackWatermark                   <- XBarrierSet::on_thread_attach
```

**Therefore, the verdict depends on the GC**:

- **G1 (default), Parallel, Serial**: Threads have no stack watermark set. `on_iteration` returns immediately on the null check and never reaches the lock.
- **ZGC (both generational Z and legacy X) and Shenandoah**: Watermarks are installed when threads attach, making this lock reachable from our signal handler.

We also confirmed that `on_iteration` does **not** check `Thread::current_in_asgct()`, so the guard from Section 4.9 does not protect this path. Across all of `libjvm.dylib`, `find_pc_desc_internal` is the sole caller of `current_in_asgct`.

**We did not reproduce an actual hang.** Running `DemoApp` under ZGC with a 1 ms sampling interval (10 seconds, 1,869 failed stack walks) exited cleanly without stalling. We can therefore confirm static reachability, not a demonstrated deadlock; reproducing one would require heavier, longer stress or a workload targeting concurrent stack processing.

**Why we cannot fix it here**: this code lives inside `libjvm`. Calling `AsyncGetCallTrace` from a signal handler inherits its internal behavior. The only mitigations—warning when ZGC/Shenandoah is detected, falling back to JVMTI sampling, or migrating once HotSpot ships a replacement API—are outside this audit's scope and are tracked in Section 8.

### 4.11 `pthread_threadid_np` / `syscall(SYS_gettid)`

**Verdict**: Safe. Used to check whether the current thread existed before attach (Section 4.7); both query only the calling thread's ID.

macOS: `pthread_threadid_np(nullptr, &id)`. Disassembly of `libsystem_pthread.dylib` shows it reads `TPIDRRO_EL0` to get the current pthread struct; when the first argument is null it branches directly to `+116`, executing `ldr x8, [x8, #0xd8]; str x8, [x19]` and returning. The `_pthread_list_lock` inside this function is only acquired when querying *another* thread; passing `nullptr` bypasses it completely.

Linux: Disassembly of glibc 2.35 `syscall` shuffles argument registers, executes a single `syscall` instruction, and writes `errno` (`mov %eax, %fs:(%rcx)`, libc's own initial-exec TLS) only on error return. `gettid` never fails. Lock-free and allocation-free.

## 5. First Thread-Local Access on macOS Calls `malloc` (Fixed)

**This is the finding where source comments contradicted reality, and the one bug introduced in our own code.**

### 5.1 Original Code

`sampler_signal.cpp` declares five thread-local variables used exclusively on the signal path: `tl_walk_active`, `tl_walk_jump`, `tl_walk_sp`, `tl_walk_failure`, and `tl_mach_slot`. All five used this macro:

```cpp
#define VLX_SIGNAL_TLS __thread __attribute__((tls_model("initial-exec")))
```

The accompanying comment explained that in a `dlopen`-loaded library, `__thread` defaults to dynamic TLS and calls `__tls_get_addr`, which calls `malloc` on first access per thread—deadlocking on the non-reentrant allocator lock if a signal interrupts `malloc`. `initial-exec` turns accesses into a fixed offset from the thread pointer, avoiding the problem.

The comment added: **"Verified zero `tlv_get_addr` calls in the macOS binary."**

### 5.2 Why That Claim Was Wrong

Darwin Mach-O does not implement ELF TLS models; the `tls_model` attribute is ignored. Every `__thread` variable becomes a descriptor in `__DATA,__thread_vars`, accessed like this:

```
418f4: adrp x0, 0x54000
418f8: add  x0, x0, #0x508       ; descriptor address
418fc: ldr  x9, [x0]             ; load function pointer from descriptor
41900: blr  x9                   ; call it to get this thread's variable address
```

`nm -a` confirms what lives at `0x54508`:

```
0000000000054508 s __ZN3vlx12_GLOBAL__N_114tl_walk_activeE
```

And `otool -l` shows `__DATA,__thread_vars` spanning `0xa8` bytes starting at `0x544d8`, squarely containing `0x54508`.

**How the original false claim happened is clear**: because the call goes through a function pointer inside the descriptor, the symbol `_tlv_get_addr` never appears in the symbol table or relocation table—`dyld_info -fixups` only shows `bind libSystem/__tlv_bootstrap`. Only disassembly reveals the indirect call. **This is a textbook example of why verifiable claims must be checked in the right place: looking at the symbol table alone produced the exact opposite conclusion.**

### 5.3 What the Function Pointer Actually Does

At runtime, dyld populates the descriptor's function pointer with `_tlv_get_addr`. Disassembly of `libdyld.dylib` via `lldb`:

```
_tlv_get_addr+0:  ldr  w16, [x0, #0x8]        ; key from descriptor
_tlv_get_addr+4:  mrs  x17, TPIDRRO_EL0
_tlv_get_addr+12: ldr  x17, [x17, x16, lsl #3]  ; equivalent to pthread_getspecific(key)
_tlv_get_addr+16: cbz  x17, _tlv_get_addr+32    ; null slot -> slow path
_tlv_get_addr+20: ldr  w16, [x0, #0xc]        ; offset of variable within block
_tlv_get_addr+24: add  x0, x17, x16
_tlv_get_addr+28: ret
_tlv_get_addr+32: ...                          ; slow path: spill registers
_tlv_get_addr+100: bl dyld::ThreadLocalVariables::instantiateVariable(...)
```

The slow path calls `instantiateVariable`, which contains:

```
instantiateVariable+52:  bl symbol stub for: malloc_type_malloc
instantiateVariable+72:  bl symbol stub for: memcpy
instantiateVariable+92:  bl symbol stub for: malloc_type_calloc
instantiateVariable+108: bl symbol stub for: pthread_setspecific
```

**Two `malloc` calls.** The fast path really is a thread-pointer load plus offset, just as the comment claimed—but only after the slow path has run once.

### 5.4 Why This Inevitably Happened Inside the Signal Handler

Those five variables are touched nowhere outside the signal path. All `__thread` variables in a given shared library share one TSD slot, so "first access" is per `(thread, dylib)`. The library's two other `thread_local` variables (`t_writing_snapshot` and `t_holds_finalize_lock` in `profiler.cpp`) live on event-recording paths—when allocation or monitor profiling is enabled, application threads usually touch them early. **When only CPU sampling is enabled, those paths never run.**

Consequently, a CPU-bound application thread receives its **first** `SIGPROF`, enters the signal handler, and hits `tl_walk_failure = kWalkOk` as the very first statement in `ProtectedCallTrace`—which is the library's first TLS access on that thread, triggering `instantiateVariable` and calling `malloc` inside the signal handler. The exact deadlock scenario the comment described for Linux also applied on macOS.

### 5.5 Fix

We added `PrimeSignalHandlerThreadLocals()` (declared in `sampler.h`, implemented at the end of `sampler_signal.cpp`) and invoke it from `Profiler::OnThreadStart`—the JVMTI `ThreadStart` callback, which runs on the new thread itself before application code starts. Touching all five variables there initializes the TLS storage up front.

`SIGPROF` is blocked around the priming sequence (two `pthread_sigmask` calls). Without masking `SIGPROF`, a signal arriving mid-priming while `instantiateVariable` is inside `malloc` would re-enter the same TLS initialization and deadlock on the same allocator lock.

**Uncovered case**: in dynamic attach mode, Java threads already running before the agent attached never trigger `ThreadStart`, so nothing primes their TLS. Their first `SIGPROF` still calls `malloc` once per thread, after which all subsequent accesses take the fast path. **This remains unresolved**; see Section 8 for the rationale.

Non-Java threads (GC, JIT compiler threads) are unaffected: `SampleCurrentThread` returns before touching any thread-local variable when no `JNIEnv` is available.

### 5.6 Regression Prevention

`tools/signal_path_scan.py` recognizes this exact Mach-O TLS access sequence (`adrp`/`add` computing an address in `__thread_vars`, `ldr` loading the function pointer, `blr` invoking it) and compares every touched variable against an explicit allowlist. Any extra variable fails the check—because nothing primes it in `OnThreadStart`. Verified negatively: adding a new `__thread` variable to the signal handler immediately triggers a failure reporting an unexpected thread-local variable on the signal path that would `malloc` on first access.

## 6. Instrumentation Runtime: Per-Channel Findings

Instrumentation has four injection channels, each with its own runtime class.

### 6.1 Per-Method Instrumentation (`mode=instrument`)

The hottest channel: called on entry and exit of every instrumented method.

| Method | Verdict | Evidence |
|---|---|---|
| `InstrumentRuntime.onEnter(I)` | Allocation-free in steady state | No `NEW`-family opcodes, no `invokedynamic`, no `monitorenter`, no `athrow` in bytecode |
| `InstrumentRuntime.onEnterCompact(I)` | Same | Same. Compacted classes enter here with the same shape plus one constant |
| `InstrumentRuntime.onExit(Object)` | Same | Same |
| `ThreadState.enter/exit/childOf/hash` | Same | Same |
| `ThreadLocal.get()` | Table lookup in steady state | First access on a thread creates `ThreadLocalMap` and one `ThreadState` (once per thread) |
| `ThreadState.growNodes()` | **Allocates**, accepted | Four parallel arrays double in capacity; call trees converge after a few thousand nodes and stop growing |
| `ThreadState.rehash()` | **Allocates**, accepted | Open-addressing hash table doubles at 50% load factor |

Lock-free: state is stored per thread. The `ALL_STATES` lock is only acquired when creating a new `ThreadState` or writing a snapshot—both cold paths.

### 6.2 Bootstrap Hooks (`vlx-agent-boot`)

The runtime injected into JDK bootstrap classes. All six hooks (`onEnter`, `onEnterObject`, `onEnterAttached`, `onExit`, `onAttachPayload`, `onAttachPayloadObject`) share the exact same structure: read a `volatile boolean`, read a `volatile` delegate reference, forward inside `try`, swallow everything in `catch (Throwable)`. **The bootstrap layer itself never allocates, never locks, and never throws.**

The `try`/`catch` executes on every call without allocating—an exception object is only allocated when an exception is actually thrown, and this layer throws none.

One **bootstrap gap** noted during the same audit (unrelated to zero-allocation): `BootProbeRuntime` implements only 6 of the 13 probe hooks, omitting `onEnterObject2`, `onExitTraced`, `onTraceInject`, `onTraceInjectExit`, `onTraceCapture`, `onControlOpen`, and `onControlClose`. `ProbeTransformer` previously picked the hook owner purely by whether the target class resided in the bootstrap region, without checking which hook was being emitted (`ProbeTransformer.java:549`). If any of those seven hooks were emitted into a bootstrap class, the resulting `INVOKESTATIC` would target a nonexistent method. That was left out of scope during the initial audit and documented for follow-up.

Addendum (2026-09-05): The four async hooks and six streaming hooks (`onStreamScope`, `onStreamScopeExit`, `onStreamBind`, `onStreamItem`, `onStreamEnd`, `onStreamWrap`) are likewise absent from the bootstrap class. `ProbeTransformer` now blocks these ten patterns in bootstrap regions so invalid calls are never emitted; the hooks themselves remain unimplemented in bootstrap, just unreachable.

Note on `onStreamWrap`: it allocates two objects per stream—a key plus the callback wrapper attached by the probe. This runs once per stream setup, not on the per-chunk hot path (chunks go through `onStreamItem`, which does not allocate).

### 6.3 Middleware Probes (`ProbeRuntime`)

**This path is NOT zero-allocation in steady state, recorded explicitly here.**

Allocation-free parts: `Local` per-thread scratch state consists solely of primitive arrays indexed by probe ID (`depth`, `payloadIdx`, `enclosingSplit`, `windowStart`, `windowCount`); rate limiting is an integer token bucket; `ProbeNative.record` takes only primitive arguments, and the JNI side creates no local references and does not allocate (verified in `probe_bridge.cpp`). The bytecode transformer also explicitly refuses to box payloads: `ProbeTransformer.pushPayload()` pushes `ACONST_NULL` for primitives or non-`String` references specifically to avoid hot-path boxing allocations.

Allocating parts:

| Location | When it allocates |
|---|---|
| `Probe.resolvePayload` and the six normalizers | Builds a payload description string (SQL, URL, Redis key, etc.) on probe hits; `ProbePayloadCache` avoids part of this with reusable `char[]` buffers |
| `SplitContext.enter` | Each time a split probe fires |
| `ProbeRuntime.publishSplit` | One `int[1]` per thread when `inheritSplits` is enabled |
| `WeakIdentityTable.put` | Boxes a `Long` value for `HashMap<Key, Long>`; this table is also `synchronized` |
| `TraceHeaderTable` | Same (`synchronized` + `HashMap`) |
| `TraceContext.currentTraceparent` | Formats a header string on each outbound trace-header injection |
| `MethodTriggerRuntime.describe` | One `StringBuilder` plus one `String` per trigger hit |
| `MethodTriggerTransformer` (`loadArgArray`) | One `Object[]` plus per-argument boxing when a rule requests arguments |
| `AsyncContext.wrap*` / `Snapshot.capture` | One wrapper object plus one snapshot object per submitted async task |
| `TaskContextTable.put` | One `Key` per `put`; this table is also `synchronized` |
| `ProbeRuntime.onAsyncBind` | One `Pending` record per async request, plus a completion callback lambda when the key is a `CompletionStage` |
| `AsyncPendingTable.put` / `take` | One `Key` per operation; this table is also `synchronized` |
| `ProbeRuntime.onStreamScope` / `onStreamBind` | Resolves a description string on scope entry; one `Open` record per opened stream |
| `StreamTable.open` / `noteItem` / `close` | One `Key` per call (`noteItem` runs once per received chunk); this table is also `synchronized` |

These costs match the event-recording rate of probes and request tracing—designed for thousands to tens of thousands of events per second, orders of magnitude lower than per-method instrumentation (tens of millions of calls per second). **Listing them here ensures "hot-path zero allocation" is not overstated as a blanket guarantee for the entire agent.**

### 6.4 Tracing Spans (`TraceContext`)

`push` and `exit` are zero-allocation: the span stack uses parallel primitive arrays, pushing and popping solely via array writes. The downstream `SpanSink.record` takes only primitives, and `nativeRecordSpan` in `trace_bridge.cpp` performs no string encoding or decoding.

Counters use `AtomicLong` (CAS, no locks).

### 6.5 Native Bridges

| File | Called per invocation? | Verdict |
|---|---|---|
| `instrument_bridge.cpp` | **No** | Used only during setup and batch flush at snapshot time; `internMethod` runs once per method, `internNode`/`addCall` run in batches during snapshot dump. Per-call work stays entirely in Java arrays |
| `probe_bridge.cpp` | `nativeRecord` is | Five primitive parameters forwarded straight to `Profiler::RecordProbeEvent`, zero allocation. Other functions (registration, payload interning, connection open/close) are setup or warm paths that construct `std::string` |
| `trace_bridge.cpp` | `nativeRecordSpan` is | Four `long`s, three `int`s, and two `long`s—zero allocation. The other two exports are startup and shutdown hooks |

## 7. Automated Checks

Three automated gates enforce these properties; all three have been negatively verified to fail when rules are violated.

### 7.1 Native Side: `tools/signal_path_scan.py`

Runs in the integration verification suite against the built `dist/libvlxagent.dylib`. Four checks: all three entry points exist, every reachable external symbol is in the allowlist, touched thread-local variables match the exact five-entry allowlist, and indirect call sites match the expected count.

**Negative verification** (each mutation turned the check red with exit code `1`):

| Mutation injected into signal handler | Reported failure |
|---|---|
| Escaping `new char[16]` | `FAIL` reporting `_Znam` on the signal path (allocates memory via `operator new`, violating hot-path rules) |
| Paired `pthread_mutex_lock`/`unlock` | `FAIL` reporting `pthread_mutex_lock` on the signal path (locks or dynamically resolves TLS) |
| New `__thread` variable | `FAIL` reporting an unexpected thread-local variable `...tl_sabotage_counter` on the signal path that would `malloc` on first access |

One subtle pitfall occurred during negative verification: the first test paired `new char[16]` with `delete[]`, and the check did not fail. Disassembly showed the compiler had elided the matched allocation/deallocation pair entirely (permitted since C++14), leaving no call in the binary. Escaping the pointer into a global atomic triggered the expected failure. **Even negative tests must be verified to actually fail.**

### 7.2 Java Side: `HotPathAllocationTest`

Runs during `mvn test`. Walks the call graph starting from the ten methods invoked directly by instrumented bytecode, bounded to `InstrumentRuntime`, `BootProbeRuntime`, and `TraceContext`. Every visited method is checked for four patterns: `NEW`-family instructions, `invokedynamic` (string concatenation and lambda capture), `monitorenter`, and `athrow`, as well as `synchronized` method modifiers. Calls leaving the scope must appear in an explicit allowlist or the test fails—hiding an allocation behind a new helper class does not bypass it.

Two companion tests guard against drift: the two exempted growth methods must still actually allocate (otherwise the exemption is stale and must be removed), and the entry-point descriptors in the test must match the runtime constants (preventing the test from silently scanning stale non-hot-path signatures).

**Negative verification**:

| Mutation injected | Reported failure |
|---|---|
| String concatenation inside `InstrumentRuntime.onEnter` | Dynamic call violation: `invokedynamic makeConcatWithConstants` |
| `new ArrayList` + `Objects.requireNonNull` inside `TraceContext.exit` | Three violations reported at once: object allocation, out-of-scope call to `ArrayList#<init>`, and out-of-scope call to `Objects#requireNonNull` |

### 7.3 Runtime: `examples/HotPathAllocApp.java`

The first two checks inspect static code; this check measures what actually happens at runtime. Bytecode scanning cannot see inside JDK methods, whereas this benchmark measures actual bytes allocated on the thread regardless of who allocated them.

Runs in the integration verification suite. Only `HotPathAllocApp$Worker` is instrumented (the measurement loop itself is excluded so loop overhead is not conflated with instrumentation overhead). After 500,000 warm-up calls so call-tree arrays finish growing, `ThreadMXBean.getCurrentThreadAllocatedBytes` measures 2,000,000 instrumented calls.

**Observed result: 0 bytes allocated across 2,000,000 instrumented calls.** The threshold is capped at 1.0 byte per call.

The benchmark first asserts that instrumentation is actually active by checking `InstrumentRuntime.invocationCount()` against the expected call count—preventing a broken attach from falsely passing with 0 bytes.

**Negative verification**: adding `new int[1]` to `InstrumentRuntime.onEnter` increased measured allocation to 24.0 bytes/call (16-byte header + 4-byte payload aligned to 8 bytes) and failed with `24.0000 bytes/call` exceeding the `1.0` limit.

## 8. Known Unresolved Items

Grouped into two categories.

### 8.1 Deliberately Out of Scope

- **`AsyncGetCallTrace` acquires a HotSpot lock under ZGC / Shenandoah** (Section 4.10). That code lives in `libjvm`. Potential mitigations—warning on ZGC/Shenandoah, falling back to JVMTI sampling, or adopting a future HotSpot API—are behavioral changes outside an audit-and-gates effort.
- **Seven missing hooks in the bootstrap probe runtime** (Section 6.2). That is a transformer owner-selection issue rather than a zero-allocation issue.
- **Allocations in probe and tracing channels** (Section 6.3). Their throughput is orders of magnitude below per-method instrumentation; whether to optimize them further is a separate topic, and this document simply states the facts.

### 8.2 Unresolved Technical Limitations

- **Pre-existing Java threads in attach mode** still call `malloc` once on their first `SIGPROF` on macOS (Section 5.5). They never fire JVMTI `ThreadStart`, and TLS can only be initialized by the thread itself—no external thread can prime it on their behalf. A complete fix requires moving those five variables into `ThreadLocalData` (accessed via the 3-instruction `pthread_getspecific` path), a structural change to the signal sampler whose risk outweighed the benefit during this pass.
- **Linux binary disassembly scan not yet implemented** (Section 0). Linux-specific notes remain source-level evidence only. `tools/signal_path_scan.py` **currently supports macOS/arm64 binaries only** and explicitly reports skipped scans on other platforms rather than falsely passing. Implementing an untested ELF scanner without verifying it against real Linux builds would create false confidence; locking down Linux requires adding ELF call-edge extraction, running it on Linux binaries, and auditing the Linux allowlist (including `__tls_get_addr`).
- **`pthread_get_stackaddr_np` / `pthread_get_stacksize_np` were not disassembled** (Section 4.6); evidence rests on source comments only.
- **`JavaVM::GetEnv` allocates on new threads** (Section 4.7), which deadlocked the JVM on 2026-10-18. It has been narrowed to pre-attach threads; pure native threads created before attach that never touched `libjvm`'s TLS still carry the same theoretical risk and remain unexcluded.
