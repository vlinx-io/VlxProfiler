package org.springframework.web.servlet;

import org.springframework.web.method.InvocableHandlerMethod;

/** Simulated Spring MVC request dispatcher. */
public final class DispatcherServlet {

    private final InvocableHandlerMethod handler;

    public DispatcherServlet(Class<?> source) {
        this.handler = new InvocableHandlerMethod(source);
    }

    public long doDispatch(long request) {
        // Burn some CPU inside the framework itself; otherwise self time is 0 and the folded node shows no cost
        long routed = 0;
        for (int i = 0; i < 9000; i++) {
            routed += (request + i) % 7;
        }
        return handler.invoke(request) + routed;
    }
}
