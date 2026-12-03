package dynamic.mapper.util;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Bounded condition polling for tests, replacing fixed {@code Thread.sleep} guesses.
 * Returns as soon as the condition holds; a timeout is a test failure.
 */
public final class TestWait {

    /** Generous upper bound; only reached when something is genuinely broken. */
    public static final Duration DEFAULT = Duration.ofSeconds(10);

    private TestWait() {
    }

    public static void until(BooleanSupplier condition, String what) {
        until(condition, DEFAULT, what);
    }

    public static void until(BooleanSupplier condition, Duration timeout, String what) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not reached within " + timeout + ": " + what);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for: " + what, e);
            }
        }
    }

    /** Waits until the thread is parked/blocked, i.e. it has reached a wait it cannot leave by itself. */
    public static void untilBlocked(Thread t, String what) {
        until(() -> {
            Thread.State s = t.getState();
            return s == Thread.State.WAITING || s == Thread.State.BLOCKED || s == Thread.State.TIMED_WAITING;
        }, "thread blocked: " + what);
    }
}
