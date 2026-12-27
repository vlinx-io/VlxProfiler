package org.hibernate.internal;

import java.lang.reflect.Method;

/**
 * Simulated Hibernate session. This is the last framework layer before invoking
 * the application business method.
 *
 * <p>Reflection is used here to instantiate the business service so that two libraries
 * with different package prefixes (Spring and Hibernate) appear consecutively on the
 * same stack—Method Filters should fold them together into a single filtered node.
 */
public final class SessionImpl {

    private final Object service;
    private final Method settle;

    public SessionImpl(Class<?> source) {
        try {
            Class<?> type = Class.forName(source.getPackageName() + ".OrderService");
            this.service = type.getDeclaredConstructor().newInstance();
            this.settle = type.getMethod("settle", long.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to assemble target application", e);
        }
    }

    public long doWork(long request) {
        long flush = 0;
        for (int i = 0; i < 7000; i++) {
            flush += (request >> (i % 8)) & 3;
        }
        try {
            return (long) settle.invoke(service, request) + flush;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
