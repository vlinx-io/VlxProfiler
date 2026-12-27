"""Unit tests for ELF call and TLS control-flow rejection boundaries (no product launch or native build)."""
import unittest
from unittest.mock import patch
from signal_path_scan import ElfX64Scanner, ElfA64Scanner, FORBIDDEN_HINTS


class ElfSignalPathTest(unittest.TestCase):
    def scan(self, body, names=(), slots=None, imports=None):
        scanner = object.__new__(ElfX64Scanner)
        scanner.by_name = dict.fromkeys(names, 0x200)
        scanner.tls_slots = slots or {}
        scanner.import_slots = imports or {}
        scanner.body = lambda _: body.splitlines()
        return scanner.scan_one("entry")

    def test_local_plt_and_tail_external_are_followed(self):
        local, external, _, indirect = self.scan(
            "100: call 200 <helper@plt>\n105: jmp 300 <free@plt>", ["helper"])
        self.assertEqual(local, {"helper"})
        self.assertEqual(external, {"free"})
        self.assertEqual(indirect, 0)
        self.assertNotIn("free", ElfX64Scanner.allowed_external)

    def test_allocation_lock_and_dynamic_tls_are_rejected(self):
        for name in ("malloc", "calloc", "_Znwm", "pthread_mutex_lock", "__tls_get_addr"):
            with self.subTest(name=name):
                _, external, _, _ = self.scan("100: call 200 <%s@plt>" % name)
                self.assertEqual(external, {name})
                self.assertNotIn(name, ElfX64Scanner.allowed_external)
                self.assertTrue(any(pattern.search(name) for pattern, _ in FORBIDDEN_HINTS))

    def test_no_label_direct_call_is_rejected(self):
        with self.assertRaises(RuntimeError):
            self.scan("100: call 200")

    def test_indirect_call_and_tail_jump_are_counted(self):
        _, _, _, count = self.scan("100: call *%rax\n105: jmp *%rbx")
        self.assertEqual(count, 2)

    def test_got_import_is_checked_instead_of_hidden_as_indirect(self):
        _, external, _, count = self.scan(
            "100: bnd call *0x100(%rip) # 800 <malloc@GLIBC_2.2.5>",
            imports={0x800: "malloc"})
        self.assertEqual(external, {"malloc"})
        self.assertEqual(count, 0)
        self.assertNotIn("malloc", ElfX64Scanner.allowed_external)

    def test_initial_exec_tls_relocation_is_recognized(self):
        _, _, tls, _ = self.scan(
            "100: mov 0x100(%rip),%rax # 800 <_DYNAMIC+0x20>\n"
            "105: mov %fs:(%rax),%ecx\n108: ret", slots={0x800: "_ZN3vlx12_GLOBAL__N_114tl_walk_activeE"})
        self.assertEqual(tls, {"tl_walk_active"})

    def test_unknown_tls_register_and_fixed_offset_are_rejected(self):
        _, _, tls, _ = self.scan("100: mov %fs:(%rax),%ecx\n105: mov %fs:0x48,%rdx")
        self.assertEqual(len(tls), 2)
        self.assertTrue(all(name.startswith("unknown FS") for name in tls))

    def test_branch_keeps_tls_state_without_linear_false_positive(self):
        _, _, tls, _ = self.scan(
            "100: mov 0x100(%rip),%rax # 800 <_DYNAMIC+0x20>\n"
            "105: jne 120 <entry+0x20>\n108: mov (%rsi),%rax\n"
            "110: jmp *%rax\n120: mov %fs:(%rax),%ecx\n125: ret",
            slots={0x800: "_ZN3vlx12_GLOBAL__N_114tl_walk_activeE"})
        self.assertEqual(tls, {"tl_walk_active"})

    def test_unknown_branch_cannot_be_hidden_by_known_branch(self):
        _, _, tls, _ = self.scan(
            "100: jne 115 <entry+0x15>\n"
            "105: mov 0x100(%rip),%rax # 800 <_DYNAMIC+0x20>\n"
            "110: jmp 120 <entry+0x20>\n115: xor %eax,%eax\n"
            "120: mov %fs:(%rax),%ecx\n125: ret",
            slots={0x800: "_ZN3vlx12_GLOBAL__N_114tl_walk_activeE"})
        self.assertIn("unknown FS register access: rax", tls)

    def test_call_clobber_cannot_reuse_stale_tls_register(self):
        _, _, tls, _ = self.scan(
            "100: mov 0x100(%rip),%rax # 800 <_DYNAMIC+0x20>\n"
            "105: call 200 <clock_gettime@plt>\n110: mov %fs:(%rax),%ecx",
            slots={0x800: "_ZN3vlx12_GLOBAL__N_114tl_walk_activeE"})
        self.assertIn("unknown FS register access: rax", tls)


class ElfAarch64SignalPathTest(unittest.TestCase):
    def test_tprel_symbol_addends_keep_the_sign(self):
        def output(command):
            if "-f" in command:
                return "file format elf64-littleaarch64"
            if "-Ws" in command:
                return "1: 00000008 4 TLS LOCAL DEFAULT 12 anchor"
            if "-Wr" in command:
                return ("00001020 000001 R_AARCH64_TLS_TPREL64 00000020 anchor - 18\n"
                        "00001028 000002 R_AARCH64_TLS_TPREL64 00000000 anchor + 8\n"
                        "00001030 000003 R_AARCH64_TLS_TPREL64 8\n")
            return "00000100 t entry"
        with patch("signal_path_scan.run", side_effect=output):
            scanner = ElfA64Scanner("fixture.so")
        self.assertEqual(scanner.tls_slots, {0x1020: 8, 0x1028: 8, 0x1030: 8})

    def scan(self, body, imports=None, dynamic=()):
        scanner = object.__new__(ElfA64Scanner)
        scanner.by_name = {"helper": 0x200}
        scanner.tls_slots = {} if imports else {0x1020: 8}
        scanner.import_slots = imports or {}
        scanner.dynamic_tls_slots = set(dynamic)
        scanner.tls_ranges = [(8, 4, "_ZN3vlx12_GLOBAL__N_1L15tl_walk_failureE"),
                              (16, 8, "_ZN3vlx12_GLOBAL__N_1L10tl_walk_spE"),
                              (24, 312, "_ZN3vlx12_GLOBAL__N_1L12tl_walk_jumpE"),
                              (336, 4, "_ZN3vlx12_GLOBAL__N_1L14tl_walk_activeE")]
        scanner.body = lambda _: body.splitlines()
        return scanner.scan_one("entry")

    def test_direct_plt_and_tail_allocation_remain_checked(self):
        local, external, _, indirect = self.scan(
            "100: bl 0x200 <helper@plt>\n104: b 0x300 <malloc@plt>")
        self.assertEqual(local, {"helper"})
        self.assertEqual(external, {"malloc"})
        self.assertEqual(indirect, 0)
        self.assertNotIn("malloc", ElfA64Scanner.allowed_external)

    def test_got_import_call_cannot_hide_as_indirect(self):
        _, external, _, indirect = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: br x2",
            imports={0x1020: "pthread_mutex_lock"})
        self.assertEqual(external, {"pthread_mutex_lock"})
        self.assertEqual(indirect, 0)
        self.assertNotIn("pthread_mutex_lock", ElfA64Scanner.allowed_external)

    def test_unknown_indirect_sites_keep_exact_count(self):
        _, _, _, count = self.scan("100: blr x3\n104: br x16")
        self.assertEqual(count, 2)

    def test_merged_tls_anchor_resolves_each_actual_field(self):
        _, _, tls, _ = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: mrs x3, TPIDR_EL0\n"
            "10c: add x4, x3, x2\n110: str wzr, [x4]\n114: ldr x0, [x4, #8]\n"
            "118: ldr w0, [x4, #0x148]\n11c: add x0, x4, #0x10\n120: bl 0x300 <__sigsetjmp@plt>\n124: ret")
        self.assertEqual(tls, {"tl_walk_failure", "tl_walk_sp", "tl_walk_active", "tl_walk_jump"})

    def test_tls_pointer_spill_survives_call_but_caller_register_does_not(self):
        _, _, tls, _ = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: mrs x3, TPIDR_EL0\n"
            "10c: add x4, x3, x2\n110: str x4, [sp, #0x10]\n114: bl 0x300 <clock_gettime@plt>\n"
            "118: ldr x4, [sp, #0x10]\n11c: ldr w0, [x4, #0x148]\n120: ret")
        self.assertEqual(tls, {"tl_walk_active", "tl_walk_failure"})

    def test_unknown_thread_pointer_and_dynamic_descriptor_are_rejected(self):
        _, _, tls, _ = self.scan("100: mrs x0, TPIDR_EL0\n104: ldr x1, [x0, #0x88]\n108: ret")
        self.assertEqual(tls, {"unknown AArch64 thread pointer access"})
        _, _, tls, _ = self.scan("100: adrp x0, 0x1000\n104: ldr x1, [x0, #0x20]\n108: ret",
                                 dynamic=(0x1020,))
        self.assertIn("dynamic AArch64 TLS descriptor", tls)

    def test_unknown_branch_cannot_be_hidden_by_known_tls_branch(self):
        _, _, tls, _ = self.scan(
            "100: mrs x0, TPIDR_EL0\n104: cbnz w5, 0x118 <entry+0x18>\n"
            "108: adrp x1, 0x1000\n10c: ldr x1, [x1, #0x20]\n110: b 0x11c <entry+0x1c>\n"
            "118: mov x1, #8\n11c: add x0, x0, x1\n120: ldr w2, [x0]\n124: ret")
        self.assertEqual(tls, {"tl_walk_failure", "unknown AArch64 thread pointer access"})

    def test_shifted_offset_is_not_silently_treated_as_unshifted(self):
        _, _, tls, _ = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: mrs x3, TPIDR_EL0\n"
            "10c: add x4, x3, x2, lsl #12\n110: ldr w0, [x4]\n114: ret")
        self.assertEqual(tls, {"unknown AArch64 TLS offset: 0x8000"})

    def test_missing_direct_target_is_not_accepted(self):
        with self.assertRaises(RuntimeError):
            self.scan("100: bl 0x200")

    def test_shifted_memory_offset_is_not_silently_ignored(self):
        _, _, tls, _ = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: mrs x3, TPIDR_EL0\n"
            "10c: ldr w0, [x3, x2, lsl #12]\n110: ret")
        self.assertEqual(tls, {"unknown AArch64 TLS offset: 0x8000"})

    def test_thread_pointer_write_is_rejected(self):
        with self.assertRaises(RuntimeError):
            self.scan("100: msr TPIDR_EL0, x0\n104: ret")

    def test_preindexed_stack_spill_does_not_use_old_stack_location(self):
        _, _, tls, _ = self.scan(
            "100: adrp x1, 0x1000\n104: ldr x2, [x1, #0x20]\n108: mrs x3, TPIDR_EL0\n"
            "10c: add x4, x3, x2\n110: str x4, [sp, #-16]!\n114: bl 0x300 <clock_gettime@plt>\n"
            "118: ldr x4, [sp], #16\n11c: ldr w0, [x4, #0x148]\n120: ret")
        self.assertEqual(tls, {"tl_walk_active", "tl_walk_failure"})


if __name__ == "__main__":
    unittest.main()
