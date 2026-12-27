// Inspect the exact bytes of command-line arguments passed from Cygwin into a native Windows
// executable at every layer.
//
// Windows only. Answers the first half of "at which layer are non-ASCII arguments lost?" by
// dumping the kernel's wide-character command line (GetCommandLineW), the CRT-converted ANSI
// command line (GetCommandLineA), and main's argv side by side in hexadecimal.
//
// Build (inside a vcvars64 environment):
//   cl /nologo /W4 /O2 winargs_probe.c
// Run (from a Cygwin shell):
//   ./winargs_probe.exe <non-ascii-arg>
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <shellapi.h>
#include <stdio.h>
#include <string.h>

#pragma comment(lib, "shell32.lib")

static void DumpBytes(const char* label, const char* s) {
    size_t n = strlen(s);
    printf("%-22s %zu bytes:", label, n);
    for (size_t i = 0; i < n; i++) printf(" %02X", (unsigned char)s[i]);
    printf("\n");
}

static void DumpWide(const char* label, const wchar_t* s) {
    size_t n = wcslen(s);
    printf("%-22s %zu UTF-16 code units:", label, n);
    for (size_t i = 0; i < n; i++) printf(" %04X", (unsigned)s[i]);
    printf("\n");
}

int main(int argc, char** argv) {
    printf("GetACP()=%u GetOEMCP()=%u GetConsoleOutputCP()=%u\n",
           GetACP(), GetOEMCP(), GetConsoleOutputCP());

    DumpWide("GetCommandLineW", GetCommandLineW());
    DumpBytes("GetCommandLineA", GetCommandLineA());

    int wargc = 0;
    wchar_t** wargv = CommandLineToArgvW(GetCommandLineW(), &wargc);
    for (int i = 1; i < argc; i++) {
        char label[32];
        snprintf(label, sizeof(label), "argv[%d]", i);
        DumpBytes(label, argv[i]);
        if (wargv != NULL && i < wargc) {
            snprintf(label, sizeof(label), "wargv[%d]", i);
            DumpWide(label, wargv[i]);
        }
    }
    if (wargv != NULL) LocalFree(wargv);
    return 0;
}
