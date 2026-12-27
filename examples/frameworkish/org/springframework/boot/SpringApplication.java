package org.springframework.boot;

import org.springframework.web.servlet.DispatcherServlet;

/** Simulated Spring Boot entry point. Real applications invoke this in a single line from {@code main}. */
public final class SpringApplication {

    private SpringApplication() {
    }

    public static long run(Class<?> source, long millis) {
        DispatcherServlet servlet = new DispatcherServlet(source);
        long deadline = System.nanoTime() + millis * 1_000_000L;
        long requests = 0;
        while (System.nanoTime() < deadline) {
            servlet.doDispatch(requests++);
        }
        return requests;
    }
}
