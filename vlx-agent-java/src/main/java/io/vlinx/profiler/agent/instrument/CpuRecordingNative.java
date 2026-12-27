package io.vlinx.profiler.agent.instrument;

/** Bounded extension registration bridge; the native agent only accepts bridge version 1 to prevent JAR/native version skew. */
public final class CpuRecordingNative {
    public static final int BRIDGE_VERSION = 1;
    public static final int CALL_TRACER = 1, COMPLEXITY = 2, PROBE_DETAILS = 3;
    public static final int MAX_PAYLOAD_BYTES = 32 * 1024 * 1024;
    private CpuRecordingNative() { }

    /** Registered runtime classes expose {@code static byte[] snapshot()} and {@code static String control(int, String)}. */
    public static boolean register(int lane, Class<?> runtime) {
        try { return nativeRegister(BRIDGE_VERSION, lane, runtime); }
        catch (Throwable ignored) { return false; }
    }
    public static boolean isAvailable() {
        try { return nativeBridgeVersion() == BRIDGE_VERSION; } catch (Throwable ignored) { return false; }
    }
    public static int internMethod(String cls, String name, String descriptor) {
        try { return nativeInternMethod(cls, name, descriptor); } catch (Throwable ignored) { return -1; }
    }
    private static native int nativeBridgeVersion();
    private static native int nativeInternMethod(String cls, String name, String descriptor);
    private static native boolean nativeRegister(int version, int lane, Class<?> runtime);
}
