package io.vlinx.profiler.agent.probe;

import io.vlinx.profiler.agent.trace.Traceparent;

import java.lang.reflect.Method;

/**
 * Reads and writes the W3C {@code traceparent} header on gRPC {@code io.grpc.Metadata} instances.
 *
 * <p>Shared by both {@link GrpcClientProbe} and {@link GrpcServerProbe}. Uses reflection throughout
 * so the agent has zero compile-time or runtime dependency on gRPC when the target application does
 * not load gRPC classes.
 *
 * <p>The {@code Metadata.Key} instance and reflective methods are cached per {@code Metadata} class
 * via {@link ClassValue} so isolated or shaded class loaders carrying separate copies of gRPC each
 * receive their own compatible {@code Key}.
 */
final class GrpcMetadata {

    private GrpcMetadata() {
    }

    /** Return the {@code traceparent} header value, or {@code null} if absent or unreadable. */
    static String read(Object metadata) {
        if (metadata == null) {
            return null;
        }
        Access access = ACCESS.get(metadata.getClass());
        if (access == Access.NONE) {
            return null;
        }
        try {
            Object value = access.get.invoke(metadata, access.key);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Replace any existing {@code traceparent} entry on {@code metadata}; returns {@code true} on success. */
    static boolean write(Object metadata, String traceparent) {
        if (metadata == null || traceparent == null) {
            return false;
        }
        Access access = ACCESS.get(metadata.getClass());
        if (access == Access.NONE) {
            return false;
        }
        try {
            // Discard existing values before putting: Metadata.put appends rather than overwrites,
            // so retried RPCs reusing a Metadata instance would otherwise emit duplicate traceparent
            // headers, which W3C Trace Context receivers reject.
            access.discardAll.invoke(metadata, access.key);
            access.put.invoke(metadata, access.key, traceparent);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final ClassValue<Access> ACCESS = new ClassValue<Access>() {
        @Override
        protected Access computeValue(Class<?> type) {
            return Access.of(type);
        }
    };

    /** Reflective handles and prebuilt {@code Metadata.Key} for one gRPC class loader, or {@link #NONE}. */
    private static final class Access {
        static final Access NONE = new Access(null, null, null, null);

        final Method get;
        final Method put;
        final Method discardAll;
        final Object key;

        Access(Method get, Method put, Method discardAll, Object key) {
            this.get = get;
            this.put = put;
            this.discardAll = discardAll;
            this.key = key;
        }

        static Access of(Class<?> metadataClass) {
            try {
                ClassLoader loader = metadataClass.getClassLoader();
                Class<?> metadata = Class.forName("io.grpc.Metadata", false, loader);
                Class<?> keyClass = Class.forName("io.grpc.Metadata$Key", false, loader);
                Class<?> marshaller =
                        Class.forName("io.grpc.Metadata$AsciiMarshaller", false, loader);
                Object ascii = metadata.getField("ASCII_STRING_MARSHALLER").get(null);
                Object key = keyClass.getMethod("of", String.class, marshaller)
                        .invoke(null, Traceparent.HEADER, ascii);
                // After type erasure, get/put/discardAll take Metadata$Key (and Object for put).
                return new Access(metadata.getMethod("get", keyClass),
                        metadata.getMethod("put", keyClass, Object.class),
                        metadata.getMethod("discardAll", keyClass), key);
            } catch (Throwable t) {
                // Not io.grpc.Metadata or incompatible gRPC version; degrade gracefully.
                return NONE;
            }
        }
    }
}
