#!/usr/bin/env python3
# Static audit of the signal sampling path: starting from the signal entry points,
# traverse all reachable functions and check for forbidden memory allocation,
# locking, or exception-throwing calls as well as unexpected thread-local variable
# (TLS) accesses.
#
# Rationale: manual audit findings in docs/zero-allocation-audit.md can drift as
# code evolves. Adding a std::string concatenation, an operator new, or a
# std::mutex inside SampleCurrentThread still compiles and passes typical tests,
# because a signal deadlock only triggers when a signal lands on a thread holding
# the same lock (potentially once in tens of thousands of samples). This script
# enforces those invariants automatically: every reachable external symbol must be
# allowlisted, every touched TLS variable must match the expected set, and any
# violation prints the exact call chain.
#
# Usage:
#   tools/signal_path_scan.py <path-to-libvlxagent>
# Output: one check per line prefixed with OK / FAIL / INFO.
#
# Coverage:
#   - Follows both direct calls (bl / call) and tail calls (branching to another
#     function or PLT/stub). Missing tail calls would miss real dependencies such
#     as ThreadRegistry::CurrentUnsafe tail-calling pthread_getspecific and
#     CrashHandler tail-calling sigaction.
#   - On macOS/arm64, recognizes TLS accesses in Mach-O: adrp/add computes the
#     descriptor address in __thread_vars, ldr loads the resolver function pointer,
#     and blr calls it. At runtime that resolver is dyld's _tlv_get_addr, which
#     calls malloc on a thread's first access. All signal-path TLS accesses are
#     therefore pinned to an exact list (see docs/zero-allocation-audit.md section 5).
#   - True indirect calls (function pointers / vtables) cannot be resolved statically,
#     so the exact count of unresolvable indirect call sites is pinned; any new
#     site fails the check and requires manual review.

import re
import os
import subprocess
import sys

# ---- Signal entry points (_GLOBAL__N_ indicates anonymous namespace linkage) ----
ENTRY_PATTERNS = [
    ("SIGPROF sampling handler", r"_ZN3vlx12_GLOBAL__N_113SignalHandlerEiP9__siginfoPv"),
    ("SIGSEGV/SIGBUS crash handler", r"_ZN3vlx12_GLOBAL__N_112CrashHandlerEiP9__siginfoPv"),
    ("Mach exception recovery entry", r"_ZN3vlx12_GLOBAL__N_117MachRecoveryEntryEv"),
]

# ---- Allowlist: external symbols permitted on the signal path ----
#
# Each entry corresponds to a verified justification in docs/zero-allocation-audit.md section 4.
# Names are compared after stripping the platform leading underscore.
ALLOWED_EXTERNAL = {
    # Explicitly async-signal-safe in POSIX.1-2017 XSH 2.4.3
    "clock_gettime",
    "memset",
    "memcpy",
    "memmove",
    "siglongjmp",
    "longjmp",
    "sigaction",
    "pthread_self",
    # Not listed in POSIX XSH 2.4.3, but verified against platform implementations
    # (see docs/zero-allocation-audit.md section 4)
    "pthread_getspecific",
    "sigaltstack",
    "sigsetjmp",
    "__sigsetjmp",
    "setjmp",
    "_setjmp",
    "pthread_get_stackaddr_np",
    "pthread_get_stacksize_np",
    # Used to check whether a thread predates agent attach (see audit section 4.11)
    "pthread_threadid_np",
    # Compiler-inserted runtime stubs, not explicit calls in profiler code
    "__stack_chk_fail",
    "__chkstk_darwin",
}

# ---- Exact set of thread-local variables permitted on the signal path ----
#
# Must match verbatim. An extra TLS variable means a new thread-local was added
# without guaranteed pre-initialization on normal execution paths (risking malloc
# inside the signal handler on first touch). A missing variable means the code
# changed without updating this list.
EXPECTED_TLS = {
    "tl_walk_active",
    "tl_walk_jump",
    "tl_walk_sp",
    "tl_walk_failure",
    "tl_mach_slot",
}

# ---- Expected number of unresolvable indirect call sites on the signal path ----
#
# The 4 audited sites are: 2 in CrashHandler (chaining non-profiler signals to the
# previous handler), 1 in SignalHandler (JNI GetEnv), and 1 in ProtectedCallTrace
# (AsyncGetCallTrace). Every indirect call is a blind spot in static analysis and
# must be reviewed manually before updating this count.
EXPECTED_INDIRECT = 4

# ---- Forbidden symbol patterns for actionable failure diagnostics ----
FORBIDDEN_HINTS = [
    (re.compile(r"^(malloc|calloc|realloc|free|reallocf|posix_memalign|valloc)"), "allocates or frees memory"),
    (re.compile(r"^_?Zn[aw]"), "allocates memory (operator new)"),
    (re.compile(r"^_?Zd[al]"), "frees memory (operator delete)"),
    (re.compile(r"^(pthread_mutex_|pthread_rwlock_|pthread_cond_|os_unfair_lock|_*tls_get_addr)"),
     "acquires a lock or resolves dynamic TLS"),
    (re.compile(r"mutex.*(lock|unlock)|lock_guard|unique_lock", re.I), "acquires a lock"),
    (re.compile(r"^__cxa_(throw|allocate_exception|begin_catch)"), "throws a C++ exception"),
    (re.compile(r"^(printf|fprintf|snprintf|vsnprintf|puts|fputs|fwrite)$"), "performs I/O"),
]

# Disassembly line patterns for arm64 Mach-O. ELF x86-64/AArch64 binaries use
# their dedicated GNU/LLVM scanners; unverified binary formats fail explicitly.
A64_HDR = re.compile(r"^([0-9a-f]+)\s+<([^>]+)>:")
A64_LINE = re.compile(r"^\s*([0-9a-f]+):\s+[0-9a-f]{8}\s+(\S+)\s*(.*)$")


def run(cmd):
    return subprocess.run(cmd, capture_output=True, text=True, check=True, timeout=30,
                          env={**os.environ, "LC_ALL": "C"}).stdout


def find_objdump():
    out = run(["xcrun", "--find", "llvm-objdump"]).strip()
    return [out] if out else ["objdump"]


def strip_underscore(name):
    return name[1:] if name.startswith("_") else name


def load_symbols(lib, nm="nm"):
    """Build address <-> symbol maps via nm -a (signal handlers are local anonymous-namespace symbols)."""
    by_addr, by_name = {}, {}
    for line in run([nm, "-a", lib]).splitlines():
        parts = line.split()
        if len(parts) < 3 or len(parts[0]) < 8:
            continue
        try:
            addr = int(parts[0], 16)
        except ValueError:
            continue
        name = parts[-1]
        by_addr.setdefault(addr, name)
        by_name.setdefault(name, addr)
    return by_addr, by_name


def macho_stub_map(lib):
    """Map each __stubs entry address to its imported symbol name."""
    stubs, in_stubs = {}, False
    for line in run(["otool", "-Iv", lib]).splitlines():
        if "Indirect symbols for (__TEXT,__stubs)" in line:
            in_stubs = True
            continue
        if line.startswith("Indirect symbols for"):
            in_stubs = "__stubs" in line
            continue
        if not in_stubs:
            continue
        m = re.match(r"^(0x[0-9a-f]+)\s+\S+\s+(\S+)", line)
        if m:
            stubs[int(m.group(1), 16)] = strip_underscore(m.group(2))
    return stubs


def macho_section(lib, seg, sect):
    """Return (start_addr, size) for a Mach-O section, or None if absent."""
    out = run(["otool", "-l", lib]).splitlines()
    for i, line in enumerate(out):
        if line.strip() == "sectname " + sect:
            if i + 1 < len(out) and out[i + 1].strip() != "segname " + seg:
                continue
            addr = size = None
            for j in range(i, min(i + 8, len(out))):
                m = re.match(r"\s*addr 0x([0-9a-f]+)", out[j])
                if m:
                    addr = int(m.group(1), 16)
                m = re.match(r"\s*size 0x([0-9a-f]+)", out[j])
                if m:
                    size = int(m.group(1), 16)
            if addr is not None and size is not None:
                return addr, size
    return None


class Scanner:
    expected_tls = EXPECTED_TLS
    expected_indirect = EXPECTED_INDIRECT
    allowed_external = ALLOWED_EXTERNAL
    entry_description = "All 3 signal entry points"
    def __init__(self, lib):
        self.lib = lib
        self.objdump = find_objdump()
        self.macho = sys.platform == "darwin"
        self.by_addr, self.by_name = load_symbols(lib)
        self.stubs = macho_stub_map(lib) if self.macho else {}
        self.tls_section = macho_section(lib, "__DATA", "__thread_vars") if self.macho else None
        self.bodies = {}

    def body(self, sym):
        if sym in self.bodies:
            return self.bodies[sym]
        out = run(self.objdump + ["-d", "--disassemble-symbols=" + sym, self.lib])
        cur, lines = None, []
        for line in out.splitlines():
            m = A64_HDR.match(line)
            if m:
                cur = m.group(2)
                continue
            if cur == sym:
                lines.append(line)
        self.bodies[sym] = lines
        return lines

    def classify_target(self, addr, label, cur_sym):
        """Classify a branch target as a local function, external symbol, or intra-function jump."""
        if addr in self.stubs:
            return ("external", self.stubs[addr])
        base = label.split("+")[0] if label else None
        if base and base != cur_sym and not base.startswith("dyld_stub_binder"):
            return ("local", base)
        if base == cur_sym:
            return (None, None)          # Intra-function branch, not a call
        if label is None or label.startswith("dyld_stub_binder"):
            named = self.by_addr.get(addr)
            if named and named != cur_sym:
                return ("local", named)
            return ("external", "unknown target@0x%x" % addr)
        return (None, None)

    def scan_one(self, sym):
        """Return (local_calls, external_symbols, tls_variables, indirect_call_count)."""
        local, external, tls = set(), set(), set()
        indirect = 0
        regs = {}        # register -> current computed immediate address
        loaded = {}      # register -> data address from which it was loaded via ldr
        for line in self.body(sym):
            m = A64_LINE.match(line)
            if not m:
                continue
            _, op, rest = m.group(1), m.group(2), m.group(3)
            operands = rest.split(";")[0]
            # Target address and objdump symbol annotation
            tgt = re.search(r"0x([0-9a-f]+)(?:\s+<([^>]*)>)?", operands)

            if op == "adrp":
                p = [x.strip() for x in operands.split(",")]
                if len(p) >= 2:
                    try:
                        regs[p[0]] = int(p[1].split()[0], 16)
                    except ValueError:
                        pass
                continue
            if op == "add":
                p = [x.strip() for x in operands.split(",")]
                if len(p) >= 3 and p[0] == p[1] and p[1] in regs and p[2].startswith("#"):
                    try:
                        regs[p[0]] = regs[p[1]] + int(p[2][1:], 0)
                    except ValueError:
                        regs.pop(p[0], None)
                elif p:
                    regs.pop(p[0], None)
                    loaded.pop(p[0], None)
                continue
            if op == "ldr":
                p = [x.strip() for x in operands.split(",", 1)]
                if len(p) == 2:
                    src = re.match(r"\[(\w+)\]$", p[1].strip())
                    if src and src.group(1) in regs:
                        loaded[p[0]] = regs[src.group(1)]
                    else:
                        loaded.pop(p[0], None)
                    regs.pop(p[0], None)
                continue
            if op in ("bl", "b"):
                if not tgt:
                    continue
                addr = int(tgt.group(1), 16)
                kind, name = self.classify_target(addr, tgt.group(2), sym)
                if kind == "external":
                    external.add(name)
                elif kind == "local":
                    local.add(name)
                continue
            if op in ("blr", "br"):
                reg = operands.strip()
                data_addr = loaded.get(reg)
                if data_addr is not None and self.tls_section is not None:
                    start, size = self.tls_section
                    if start <= data_addr < start + size:
                        tls.add(self.tls_name(data_addr))
                        continue
                indirect += 1
                continue
            # Other instructions may clobber the destination register; conservatively clear tracking.
            p = operands.split(",")
            if p:
                regs.pop(p[0].strip(), None)
                loaded.pop(p[0].strip(), None)
        return local, external, tls, indirect

    def tls_name(self, addr):
        raw = self.by_addr.get(addr)
        if raw is None:
            return "unknown TLS variable@0x%x" % addr
        m = re.search(r"_ZN3vlx12_GLOBAL__N_1\d+(\w+?)E$", raw)
        return m.group(1) if m else raw

    def entries(self):
        found = []
        for label, pattern in ENTRY_PATTERNS:
            hit = [n for n in self.by_name if re.search(pattern, n)]
            found.append((label, hit[0] if hit else None))
        return found


class ElfX64Scanner(Scanner):
    """GNU objdump/readelf scanner: direct calls, PLT, tail calls, and initial-exec TLS."""
    expected_tls = EXPECTED_TLS - {"tl_mach_slot"}
    entry_description = "Both Linux signal entry points (Mach recovery entry is macOS-only)"
    # glibc FORTIFY routes siglongjmp to __longjmp_chk; its abort branch for invalid
    # jumps behaves like __stack_chk_fail and is not part of normal sampling execution.
    allowed_external = (ALLOWED_EXTERNAL - {
        "pthread_get_stackaddr_np", "pthread_get_stacksize_np", "pthread_threadid_np", "__chkstk_darwin"
    }) | {"__longjmp_chk", "syscall"}

    def __init__(self, lib):
        self.lib = lib
        self.objdump = ["objdump"]
        if "file format elf64-x86-64" not in run(self.objdump + ["-f", lib]):
            raise RuntimeError("This ELF scanner is only verified for Linux x86-64; other architectures are not verified")
        self.by_addr, self.by_name = load_symbols(lib)
        self.bodies = {}
        symbols = {}
        for line in run(["readelf", "-Ws", lib]).splitlines():
            parts = line.split()
            if len(parts) >= 8 and parts[3] == "TLS" and parts[6] != "UND":
                symbols[int(parts[1], 16)] = parts[7]
        self.tls_slots = {}
        self.import_slots = {}
        for line in run(["readelf", "-Wr", lib]).splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[2] in ("R_X86_64_GLOB_DAT", "R_X86_64_JUMP_SLOT"):
                self.import_slots[int(parts[0], 16)] = parts[4].split("@")[0]
            if len(parts) >= 4 and parts[2] == "R_X86_64_TPOFF64":
                if len(parts) == 4:
                    name = symbols.get(int(parts[3], 16))
                else:
                    name = parts[4] if len(parts) >= 5 else None
                self.tls_slots[int(parts[0], 16)] = name or "unknown TLS relocation"
        self.tls_section = True

    def body(self, sym):
        if sym not in self.bodies:
            text = run(self.objdump + ["-d", "--no-show-raw-insn", "--disassemble=" + sym, self.lib])
            active = False
            lines = []
            for line in text.splitlines():
                header = A64_HDR.match(line)
                if header:
                    active = header.group(2) == sym
                elif active and re.match(r"^\s*[0-9a-f]+:", line):
                    lines.append(line)
            if not lines:
                raise RuntimeError("Failed to read disassembly of reachable function: " + sym)
            self.bodies[sym] = lines
        return self.bodies[sym]

    def entries(self):
        found = []
        for label, pattern in ENTRY_PATTERNS[:2]:
            pattern = pattern.replace("__siginfo", "siginfo_t")
            hits = [name for name in self.by_name if re.fullmatch(pattern, name)]
            found.append((label, hits[0] if len(hits) == 1 else None))
        return found

    @staticmethod
    def tls_label(name):
        match = re.search(r"_ZN3vlx12_GLOBAL__N_1\d+(\w+?)E$", name)
        return match.group(1) if match else name

    def scan_one(self, sym):
        local, external, tls = set(), set(), set()
        indirect = 0
        instructions = []
        for line in self.body(sym):
            match = re.match(r"^\s*([0-9a-f]+):\s+(\S+)\s*(.*)$", line)
            if not match:
                raise RuntimeError("Failed to parse reachable instruction: " + sym)
            address, op, operands = match.groups()
            if op in ("bnd", "notrack"):
                op, operands = operands.split(None, 1)
            instructions.append((int(address, 16), op, operands))
            if op in ("call", "callq", "jmp", "jmpq"):
                if operands.startswith("*"):
                    comment = re.search(r"#\s*([0-9a-f]+)\s+<", operands)
                    slot = int(comment.group(1), 16) if comment else None
                    imported = self.import_slots.get(slot)
                    if imported:
                        (local if imported in self.by_name else external).add(imported)
                    else:
                        indirect += 1
                else:
                    target = re.match(r"([0-9a-f]+)\s+<([^>]+)>", operands)
                    if not target:
                        raise RuntimeError("Failed to resolve direct call target: " + sym)
                    name = target.group(2).split("+")[0].split("@")[0]
                    if name != sym:
                        (local if name in self.by_name else external).add(name)
                continue
            comment = re.search(r"#\s*([0-9a-f]+)\s+<", operands)
            slot = int(comment.group(1), 16) if comment else None
            name = self.tls_slots.get(slot)
            if name:
                tls.add(self.tls_label(name))
            for offset in re.findall(r"%fs:(0x[0-9a-f]+)", operands):
                if int(offset, 16) not in (0, 0x28):
                    tls.add("unknown FS fixed offset: " + offset)

        # Propagate register state along intra-function control flow; linear scanning
        # would leak register writes across unrelated branches. Every distinct state
        # is checked so an unknown source cannot be masked by a known branch.
        addresses = {row[0]: i for i, row in enumerate(instructions)}
        frontier, seen = [(0, ())], set()
        aliases = {"e" + name[1:]: name for name in ("rax", "rbx", "rcx", "rdx", "rsi", "rdi", "rbp", "rsp")}
        def register(name):
            return aliases.get(name, name)
        while frontier:
            index, state = frontier.pop()
            if (index, state) in seen:
                continue
            seen.add((index, state))
            if len(seen) > 50000:
                raise RuntimeError("TLS control-flow state exceeded bounded budget: " + sym)
            regs = dict(state)
            _, op, operands = instructions[index]
            for name in re.findall(r"%fs:\(%(\w+)\)", operands):
                if register(name) not in regs:
                    tls.add("unknown FS register access: " + name)
            comment = re.search(r"#\s*([0-9a-f]+)\s+<", operands)
            slot = int(comment.group(1), 16) if comment else None
            name = self.tls_slots.get(slot)
            text = operands.split("#")[0].strip()
            dest = re.search(r"(?:^|,)%([a-z0-9]+)$", text)
            if dest and op.startswith(("mov", "lea")):
                source = re.match(r"%(\w+),", text)
                value = name or (regs.get(register(source.group(1))) if source else None)
                if value:
                    regs[register(dest.group(1))] = value
                else:
                    regs.pop(register(dest.group(1)), None)
            elif dest and not op.startswith(("cmp", "test", "push")):
                if not (op == "add" and text.startswith("%fs:0x0,")):
                    regs.pop(register(dest.group(1)), None)
            if op.startswith("call"):
                for name in ("rax", "rcx", "rdx", "rsi", "rdi", "r8", "r9", "r10", "r11"):
                    regs.pop(name, None)
            next_state = tuple(sorted(regs.items()))
            target = re.match(r"([0-9a-f]+)\s+<", operands)
            if op.startswith("j"):
                address = int(target.group(1), 16) if target else None
                if address in addresses:
                    frontier.append((addresses[address], next_state))
                if op in ("jmp", "jmpq"):
                    continue
            if not op.startswith("ret") and index + 1 < len(instructions):
                frontier.append((index + 1, next_state))
        return local, external, tls, indirect


class ElfA64Scanner(ElfX64Scanner):
    """AArch64 ELF scanner: tracks initial-exec TLS anchors, branches, and caller-saved registers."""

    def __init__(self, lib):
        self.lib = lib
        llvm = sys.platform == "darwin"
        self.objdump = ["llvm-objdump" if llvm else "objdump"]
        self.llvm = llvm
        readelf, nm = ("llvm-readelf", "llvm-nm") if llvm else ("readelf", "nm")
        if "elf64-littleaarch64" not in run(self.objdump + ["-f", lib]):
            raise RuntimeError("AArch64 scanner requires a little-endian ELF64 AArch64 binary")
        self.by_addr, self.by_name = load_symbols(lib, nm)
        self.bodies, self.tls_slots, self.import_slots = {}, {}, {}
        self.tls_ranges, self.dynamic_tls_slots = [], set()
        for line in run([readelf, "-Ws", lib]).splitlines():
            parts = line.split()
            if len(parts) >= 8 and parts[3] == "TLS" and parts[6] != "UND" and int(parts[2]):
                self.tls_ranges.append((int(parts[1], 16), int(parts[2]), parts[7]))
        for line in run([readelf, "-Wr", lib]).splitlines():
            parts = line.split()
            if len(parts) < 4:
                continue
            kind, slot = parts[2], int(parts[0], 16) if re.fullmatch(r"[0-9a-f]+", parts[0]) else None
            if slot is None:
                continue
            if kind in ("R_AARCH64_GLOB_DAT", "R_AARCH64_JUMP_SLOT") and len(parts) >= 5:
                self.import_slots[slot] = parts[4].split("@")[0]
            elif kind == "R_AARCH64_TLS_TPREL64":
                # Symbol-less local relocations point directly to an anchor inside the TLS module via addend.
                value = int(parts[3], 16)
                if len(parts) >= 5:
                    value += (-1 if "-" in parts[4:] else 1) * int(parts[-1], 16)
                self.tls_slots[slot] = value
            elif kind == "R_AARCH64_TLSDESC":
                self.dynamic_tls_slots.update((slot, slot + 8))
        self.tls_section = True

    def body(self, sym):
        if sym not in self.bodies:
            option = "--disassemble-symbols=" if self.llvm else "--disassemble="
            text = run(self.objdump + ["-d", "--no-show-raw-insn", option + sym, self.lib])
            active, lines = False, []
            for line in text.splitlines():
                header = A64_HDR.match(line)
                if header:
                    active = header.group(2) == sym
                elif active and re.match(r"^\s*[0-9a-f]+:", line):
                    lines.append(line)
            if not lines:
                raise RuntimeError("Failed to read reachable AArch64 function: " + sym)
            self.bodies[sym] = lines
        return self.bodies[sym]

    def entries(self):
        found = []
        for label, pattern in ENTRY_PATTERNS[:2]:
            pattern = pattern.replace("_N_1", "_N_1L?").replace("__siginfo", "siginfo_t")
            hits = [name for name in self.by_name if re.fullmatch(pattern, name)]
            found.append((label, hits[0] if len(hits) == 1 else None))
        return found

    @staticmethod
    def tls_label(name):
        match = re.search(r"_ZN3vlx12_GLOBAL__N_1L?\d+(\w+?)E$", name)
        return match.group(1) if match else name

    def scan_one(self, sym):
        local, external, tls, indirect_sites = set(), set(), set(), set()
        instructions = []
        for line in self.body(sym):
            match = re.match(r"^\s*([0-9a-f]+):\s+(\S+)\s*(.*)$", line)
            if not match:
                raise RuntimeError("Failed to parse reachable AArch64 instruction: " + sym)
            address, op, operands = match.groups()
            instructions.append((int(address, 16), op, operands.split("//")[0].strip()))
        addresses = {row[0]: i for i, row in enumerate(instructions)}

        def reg(name):
            return "x" + name[1:] if re.fullmatch(r"w\d+", name) else name

        def immediate(value):
            return int(value.strip().lstrip("#"), 0)

        def combine(left, right, subtract=False):
            if left is None or right is None:
                if any(v and v[0] in ("tp", "tls", "tls-offset", "unknown-tls") for v in (left, right)):
                    return ("unknown-tls", 0)
                return None
            if right[0] == "number":
                if left[0] in ("address", "stack", "tls", "tls-offset"):
                    return (left[0], left[1] + (-right[1] if subtract else right[1]))
                if left[0] == "tp":
                    return ("unknown-tls", 0)
            if {left[0], right[0]} == {"tp", "tls-offset"} and not subtract:
                return ("tls", right[1] if right[0] == "tls-offset" else left[1])
            if any(v[0] in ("tp", "tls", "tls-offset", "unknown-tls") for v in (left, right)):
                return ("unknown-tls", 0)
            return None

        def touch(value):
            if value is None:
                return
            if value[0] == "tls":
                matches = {self.tls_label(name) for start, size, name in self.tls_ranges
                           if start <= value[1] < start + size}
                tls.update(matches or {"unknown AArch64 TLS offset: 0x%x" % value[1]})
            elif value[0] in ("tp", "unknown-tls"):
                tls.add("unknown AArch64 thread pointer access")

        frontier, seen = [(0, (("sp", ("stack", 0)),))], set()
        while frontier:
            index, state = frontier.pop()
            if (index, state) in seen:
                continue
            seen.add((index, state))
            if len(seen) > 50000:
                raise RuntimeError("AArch64 TLS control-flow state exceeded bounded budget: " + sym)
            regs = dict(state)
            address, op, operands = instructions[index]
            parts = [part.strip() for part in operands.split(",")]
            target = re.search(r"(?:0x)?([0-9a-f]+)\s+<([^>]+)>", operands)
            dest = reg(parts[0]) if parts else ""
            memory = re.search(r"\[(\w+)(?:,\s*([^\]]+))?\]", operands)
            value = None
            if memory:
                value = regs.get(reg(memory.group(1)))
                offset = memory.group(2)
                if offset:
                    offsets = [item.strip() for item in offset.split(",")]
                    operand = offsets[0]
                    right = ("number", immediate(operand)) if operand.startswith("#") else regs.get(reg(operand))
                    if len(offsets) > 1:
                        shift = re.fullmatch(r"lsl #([0-9]+)", offsets[1]) if len(offsets) == 2 else None
                        right = (right[0], right[1] << int(shift.group(1))) if shift and right and right[0] in ("number", "tls-offset") else None
                    value = combine(value, right)
                if operands[memory.end():].startswith("!"):
                    regs[reg(memory.group(1))] = value
                touch(value)
                if value and value[0] == "address" and value[1] in self.dynamic_tls_slots:
                    tls.add("dynamic AArch64 TLS descriptor")
            if op in ("bl", "b"):
                if not target:
                    raise RuntimeError("Failed to resolve AArch64 direct call target: " + sym)
                name = target.group(2).split("+")[0].split("@")[0]
                if name != sym:
                    (local if name in self.by_name else external).add(name)
            elif op in ("blr", "br"):
                callee = regs.get(dest)
                if callee and callee[0] == "import":
                    (local if callee[1] in self.by_name else external).add(callee[1])
                else:
                    indirect_sites.add(address)
            elif op == "mrs":
                regs[dest] = ("tp", 0) if len(parts) == 2 and parts[1].lower() == "tpidr_el0" else None
            elif op == "msr" and dest.lower() == "tpidr_el0":
                raise RuntimeError("Signal path modifies AArch64 thread pointer; TLS audit is invalid")
            elif op == "adrp":
                regs[dest] = ("address", int(parts[1].split()[0], 16))
            elif op in ("add", "sub") and len(parts) >= 3:
                right = ("number", immediate(parts[2])) if parts[2].startswith("#") else regs.get(reg(parts[2]))
                if len(parts) > 3:
                    shift = re.fullmatch(r"lsl #([0-9]+)", parts[3]) if len(parts) == 4 else None
                    if shift and right and right[0] in ("number", "tls-offset"):
                        right = (right[0], right[1] << int(shift.group(1)))
                    else:
                        right = None
                regs[dest] = combine(regs.get(reg(parts[1])), right, op == "sub")
            elif op == "mov" and len(parts) == 2:
                regs[dest] = ("number", immediate(parts[1])) if parts[1].startswith("#") else regs.get(reg(parts[1]))
            elif op.startswith("ldr"):
                if value and value[0] == "address" and value[1] in self.tls_slots:
                    regs[dest] = ("tls-offset", self.tls_slots[value[1]])
                elif value and value[0] == "address" and value[1] in self.import_slots:
                    regs[dest] = ("import", self.import_slots[value[1]])
                elif value and value[0] == "stack":
                    regs[dest] = regs.get("stack:%d" % value[1])
                else:
                    regs.pop(dest, None)
            elif op.startswith("str"):
                if value and value[0] == "stack":
                    regs["stack:%d" % value[1]] = regs.get(dest)
            elif op == "ldp":
                for n, name in enumerate(parts[:2]):
                    key = "stack:%d" % (value[1] + n * (4 if name.startswith("w") else 8)) if value and value[0] == "stack" else None
                    regs[reg(name)] = regs.get(key)
            elif op == "stp":
                if value and value[0] == "stack":
                    for n, name in enumerate(parts[:2]):
                        regs["stack:%d" % (value[1] + n * (4 if name.startswith("w") else 8))] = regs.get(reg(name))
            elif not (op.startswith(("b.", "cb", "tb", "st", "cmp", "cmn", "tst")) or op in ("ret", "nop", "b", "bl", "blr", "br")):
                # Unsupported register transformations must not silently drop thread-pointer taint.
                incoming = [regs.get(reg(part)) for part in parts]
                regs[dest] = (("unknown-tls", 0) if any(v and v[0] in ("tp", "tls", "tls-offset", "unknown-tls")
                                                                        for v in incoming) else None)
            if memory:
                post = re.fullmatch(r",\s*(#[^,]+)", operands[memory.end():])
                if post:
                    base = reg(memory.group(1))
                    regs[base] = combine(regs.get(base), ("number", immediate(post.group(1))))
            if op in ("bl", "blr"):
                for name in ("x0", "x1", "x2", "x3", "x4", "x5", "x6", "x7"):
                    if regs.get(name) and regs[name][0] == "tls":
                        touch(regs[name])
                for n in range(19):
                    regs.pop("x%d" % n, None)
            next_state = tuple(sorted((key, item) for key, item in regs.items() if item is not None))
            if op == "b" or op.startswith(("b.", "cb", "tb")):
                location = int(target.group(1), 16) if target else None
                if location in addresses:
                    frontier.append((addresses[location], next_state))
                elif op != "b":
                    raise RuntimeError("Failed to follow AArch64 conditional branch: " + sym)
                if op == "b":
                    continue
            if op not in ("ret", "br") and index + 1 < len(instructions):
                frontier.append((index + 1, next_state))
        return local, external, tls, len(indirect_sites)


def main():
    if len(sys.argv) < 2:
        print("FAIL Usage: signal_path_scan.py <path-to-libvlxagent>")
        return 2
    with open(sys.argv[1], "rb") as binary:
        header = binary.read(20)
    if header.startswith(b"\x7fELF") and header[4:6] == b"\x02\x01":
        machine = int.from_bytes(header[18:20], "little")
        if machine == 183:
            scanner = ElfA64Scanner(sys.argv[1])
        elif machine == 62 and sys.platform == "linux":
            scanner = ElfX64Scanner(sys.argv[1])
        else:
            raise RuntimeError("Current ELF architecture or toolchain combination is not verified")
    elif sys.platform == "darwin":
        scanner = Scanner(sys.argv[1])
    else:
        print("FAIL No verified signal-path binary scanner is available for this platform; audit skipped")
        return 2

    entries = scanner.entries()
    missing = [label for label, sym in entries if sym is None]
    if missing:
        # Missing an entry point means nothing was scanned; always fail loudly.
        for label in missing:
            print("FAIL Signal-path audit: entry point '%s' not found; scan did not cover it" % label)
        return 1
    print("OK %s found in the symbol table" % scanner.entry_description)

    seen, order = set(), []
    external, tls_touched, indirect_sites = {}, {}, {}
    frontier = [(sym, [label]) for label, sym in entries]
    while frontier:
        sym, path = frontier.pop(0)
        if sym in seen:
            continue
        seen.add(sym)
        order.append(sym)
        local, ext, tls, nblr = scanner.scan_one(sym)
        if nblr:
            indirect_sites[sym] = nblr
        for e in ext:
            external.setdefault(e, path + [sym])
        for t in tls:
            tls_touched.setdefault(t, path + [sym])
        for c in local:
            if c not in seen:
                frontier.append((c, path + [sym]))

    print("INFO Reachable local functions (%d): %s" % (len(order), ", ".join(order)))
    print("INFO Reachable external symbols (%d): %s" % (len(external), ", ".join(sorted(external))))

    failed = 0
    for name in sorted(external):
        if name in scanner.allowed_external:
            continue
        why = "not in the allowlist"
        for pattern, hint in FORBIDDEN_HINTS:
            if pattern.search(name):
                why = "it " + hint + ", violating the signal-path rules"
                break
        print("FAIL Forbidden external symbol %s on signal path: %s. Call chain: %s"
              % (name, why, " -> ".join(external[name][1:])))
        failed += 1
    if failed == 0:
        print("OK All %d reachable external symbols on the signal path are allowlisted" % len(external))

    if scanner.tls_section is None:
        print("INFO TLS access tracking is not supported on this platform; skipped")
    else:
        got = set(tls_touched)
        print("INFO TLS variables touched on signal path: %s" % (", ".join(sorted(got)) or "(none)"))
        extra = got - scanner.expected_tls
        gone = scanner.expected_tls - got
        for name in sorted(extra):
            print("FAIL Unexpected TLS access %s on signal path without storage-model and "
                  "pre-initialization audit justification (see docs/zero-allocation-audit.md section 5). "
                  "Call chain: %s" % (name, " -> ".join(tls_touched[name][1:])))
            failed += 1
        for name in sorted(gone):
            print("FAIL Expected TLS variable %s is no longer reachable on the signal path; "
                  "update EXPECTED_TLS if intentional" % name)
            failed += 1
        if not extra and not gone:
            print("OK Signal-path TLS variables match the exact expected set of %d" % len(scanner.expected_tls))

    total_indirect = sum(indirect_sites.values())
    for sym in sorted(indirect_sites):
        print("INFO   %s: %d site(s)" % (sym, indirect_sites[sym]))
    if total_indirect == scanner.expected_indirect:
        print("OK Reachable unresolvable indirect call sites match the exact expected count (%d)" % scanner.expected_indirect)
    else:
        print("FAIL Found %d reachable unresolvable indirect call site(s), expected %d. "
              "Every additional site is a new blind spot in static analysis and must be reviewed "
              "manually before updating EXPECTED_INDIRECT" % (total_indirect, scanner.expected_indirect))
        failed += 1
    return 1 if failed else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, subprocess.SubprocessError, RuntimeError, ValueError) as error:
        print("FAIL Signal-path audit did not complete: %s" % error)
        sys.exit(2)
