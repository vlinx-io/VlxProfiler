package org.h2;

/** Stub JDBC statement class used to verify probe discovery and instrumentation; its package matches the JDBC probe prefix. */
public class FakeStatement {

    public boolean execute(String sql) {
        burn(200_000);
        return true;
    }

    public int executeUpdate(String sql) {
        burn(100_000);
        return 1;
    }

    /** Method that the probe must leave untouched, used to verify there is no unintended instrumentation. */
    public String describe() {
        return "fake statement";
    }

    private static void burn(int rounds) {
        long acc = 0;
        for (int i = 0; i < rounds; i++) {
            acc += i;
        }
        if (acc == Long.MIN_VALUE) {
            System.out.println("prevent dead-code elimination");
        }
    }
}
