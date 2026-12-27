package guide;

import java.util.Map;

/**
 * Scenario {@code deadlock}: account transfer.
 *
 * <p><b>Planted defect</b>: {@link #transfer} locks the source account first and the destination
 * account second. When A-to-B and B-to-A transfers execute concurrently, each thread acquires one
 * monitor and blocks waiting for the other, producing a deadlock. The 50 ms sleep between locks
 * ensures the two threads interleave reliably on every run.
 *
 * <p><b>Expected finding</b>: Monitors analysis reports a cycle involving two threads and two
 * {@code guide.TransferService$Account} monitors, both threads in {@code BLOCKED} state at
 * {@code TransferService.transfer}. Once deadlocked, only unrelated endpoints such as {@code /ping}
 * continue to succeed.
 *
 * <p><b>Proper fix</b>: enforce a consistent global lock ordering by account ID so both transfer
 * directions always acquire the lower-ID account first.
 */
final class TransferService {

    private static final Map<String, Account> ACCOUNTS = Map.of(
            "A", new Account("A", 1_000_000),
            "B", new Account("B", 1_000_000));

    private TransferService() {
    }

    static boolean transfer(String fromId, String toId, long amount) {
        Account from = ACCOUNTS.get(fromId);
        Account to = ACCOUNTS.get(toId);
        if (from == null || to == null || from == to) {
            return false;
        }
        synchronized (from) {
            Waits.sleep(50);
            synchronized (to) {
                from.balance -= amount;
                to.balance += amount;
                return true;
            }
        }
    }

    static final class Account {
        final String id;
        long balance;

        Account(String id, long balance) {
            this.id = id;
            this.balance = balance;
        }
    }
}
