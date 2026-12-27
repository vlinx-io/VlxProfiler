package com.example.shop;

import org.springframework.boot.SpringApplication;

/**
 * Entry point of the target application. It does one thing: hands control over
 * to the "framework" and waits.
 *
 * <p>This mirrors the {@code main} method of a real Spring Boot application: a single
 * {@code SpringApplication.run} call, with the rest of the call stack dominated by
 * framework frames. Your own code ends up buried deep in the Call Tree starting here.
 */
public final class ShopApplication {

    public static void main(String[] args) {
        long seconds = args.length > 0 ? Long.parseLong(args[0]) : 8;
        System.out.println("Target started, running for " + seconds + " seconds");
        long handled = SpringApplication.run(ShopApplication.class, seconds * 1000L);
        System.out.println("Handled " + handled + " requests");
    }
}
