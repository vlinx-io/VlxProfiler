package org.springframework.aop.framework;

import org.springframework.transaction.interceptor.TransactionInterceptor;

/** Simulated Spring AOP proxy interception. Real stacks typically wrap several interceptor layers here. */
public final class CglibAopProxy {

    private final TransactionInterceptor interceptor;

    public CglibAopProxy(Class<?> source) {
        this.interceptor = new TransactionInterceptor(source);
    }

    public long intercept(long request) {
        long chain = 0;
        for (int i = 0; i < 6000; i++) {
            chain += (request * 31 + i) % 11;
        }
        return interceptor.invoke(request) + chain;
    }
}
