package org.springframework.transaction.interceptor;

import org.hibernate.internal.SessionImpl;

/** Simulated Spring transaction interceptor. */
public final class TransactionInterceptor {

    private final SessionImpl session;

    public TransactionInterceptor(Class<?> source) {
        this.session = new SessionImpl(source);
    }

    public long invoke(long request) {
        long tx = 0;
        for (int i = 0; i < 5000; i++) {
            tx += (request + i * 7L) % 13;
        }
        return session.doWork(request) + tx;
    }
}
