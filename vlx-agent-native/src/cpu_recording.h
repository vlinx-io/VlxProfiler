#ifndef VLX_CPU_RECORDING_H
#define VLX_CPU_RECORDING_H
#include <jni.h>
#include <string>
#include <vector>
#include <cstdint>
namespace vlx {
// Aligned with WireProtocol/VlxFormat shared IDs; payload layout is versioned independently per lane.
constexpr int kCpuRecordingBridgeVersion = 1;
constexpr size_t kCpuRecordingMaxBytes = 32 * 1024 * 1024;
std::vector<uint8_t> CpuRecordingSnapshot(JNIEnv* jni, int lane);
void CpuRecordingSetGlobalProbe(JavaVM* vm, bool on);
bool CpuRecordingControl(JNIEnv* jni, int command, const std::string& arg, std::string* result);
}
#endif
