package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Invocation-local cooperative budget. No scheduler or background work survives close(). */
public final class RecoveryWorkSlice implements AutoCloseable {
  private static final ThreadLocal<RecoveryWorkSlice> CURRENT = new ThreadLocal<>();
  private static final Duration SOFT_LIMIT = Duration.ofMinutes(10);
  private static final Duration HARD_LIMIT = Duration.ofMinutes(45);
  private final LongSupplier ticker;
  private final long started;
  private final long softNanos;
  private final long hardNanos;

  public static final class Yield extends RuntimeException {
    private Yield() {
      super("Recovery work slice completed", null, false, false);
    }
  }

  public static RecoveryWorkSlice open() {
    return new RecoveryWorkSlice(System::nanoTime, SOFT_LIMIT, HARD_LIMIT);
  }

  RecoveryWorkSlice(LongSupplier ticker, Duration softLimit, Duration hardLimit) {
    if (CURRENT.get() != null
        || softLimit.isNegative()
        || softLimit.isZero()
        || hardLimit.compareTo(softLimit) <= 0) {
      throw new IllegalArgumentException("Invalid or nested recovery work slice");
    }
    this.ticker = Objects.requireNonNull(ticker);
    started = ticker.getAsLong();
    softNanos = softLimit.toNanos();
    hardNanos = hardLimit.toNanos();
    CURRENT.set(this);
  }

  public static boolean exhausted() {
    var current = CURRENT.get();
    return current != null && current.elapsed() >= current.softNanos;
  }

  /** Only call at restartable boundaries, never after persisting SENDING. */
  public static void yieldIfExhausted() {
    if (exhausted()) throw new Yield();
  }

  /** Safety stop for a single unusually long operation, with time left to record UNCERTAIN. */
  public static void requireTimeRemaining() {
    var current = CURRENT.get();
    if (current != null && current.elapsed() >= current.hardNanos) {
      throw new IllegalStateException("Recovery invocation safety deadline exceeded");
    }
  }

  private long elapsed() {
    return ticker.getAsLong() - started;
  }

  @Override
  public void close() {
    CURRENT.remove();
  }
}
