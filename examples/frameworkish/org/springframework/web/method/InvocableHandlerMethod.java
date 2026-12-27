package org.springframework.web.method;

import org.springframework.aop.framework.CglibAopProxy;

/** Simulated Spring handler method invocation. */
public final class InvocableHandlerMethod {

    private final CglibAopProxy proxy;

    public InvocableHandlerMethod(Class<?> source) {
        this.proxy = new CglibAopProxy(source);
    }

    public long invoke(long request) {
        long args = 0;
        for (int i = 0; i < 8000; i++) {
            args += (request ^ i) & 15;
        }
        return proxy.intercept(request) + args;
    }
}
