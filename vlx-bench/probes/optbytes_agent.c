// Inspect the exact bytes received in Agent_OnLoad / Agent_OnAttach options.
//
// This minimal JVMTI agent prints the options string handed to it by the JVM as hex bytes
// and returns JNI_OK without requesting any capabilities. It answers the second half of
// "at which layer are non-ASCII agent options lost?" -- what remains of the argument string
// by the time java.exe passes it to the agent.
//
// On Windows it also prints the active ANSI code page (GetACP) and the wide-character command
// line stored by the kernel (GetCommandLineW). Comparing both reveals whether replacement '?'
// characters were introduced when the launcher converted the command line via the code page,
// or whether the characters were already lost earlier.
//
// Builds on all three platforms:
//   macOS:   cc -shared -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/darwin" -o liboptbytes.dylib optbytes_agent.c
//   Linux:   cc -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -o liboptbytes.so optbytes_agent.c
//   Windows: cl /nologo /LD /I"%JAVA_HOME%\include" /I"%JAVA_HOME%\include\win32" optbytes_agent.c /Fe:optbytes.dll
// Run:
//   java -agentpath:<lib-path>=name=<non-ascii-arg> -cp . ArgBytes <non-ascii-arg>
#include <jvmti.h>
#include <stdio.h>
#include <string.h>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif

static void DumpBytes(const char* label, const char* s) {
    if (s == NULL) {
        fprintf(stderr, "[optbytes] %s: (null)\n", label);
        return;
    }
    size_t n = strlen(s);
    fprintf(stderr, "[optbytes] %s %zu bytes:", label, n);
    for (size_t i = 0; i < n; i++) fprintf(stderr, " %02X", (unsigned char)s[i]);
    fprintf(stderr, "\n[optbytes] %s raw: %s\n", label, s);
}

static void DumpPlatform(void) {
#ifdef _WIN32
    fprintf(stderr, "[optbytes] GetACP()=%u\n", GetACP());
    const wchar_t* cmd = GetCommandLineW();
    size_t n = wcslen(cmd);
    fprintf(stderr, "[optbytes] GetCommandLineW %zu UTF-16 code units:", n);
    for (size_t i = 0; i < n; i++) fprintf(stderr, " %04X", (unsigned)cmd[i]);
    fprintf(stderr, "\n");
#endif
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM* vm, char* options, void* reserved) {
    (void)vm;
    (void)reserved;
    DumpPlatform();
    DumpBytes("Agent_OnLoad options", options);
    return JNI_OK;
}

JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
    (void)vm;
    (void)reserved;
    DumpPlatform();
    DumpBytes("Agent_OnAttach options", options);
    return JNI_OK;
}
