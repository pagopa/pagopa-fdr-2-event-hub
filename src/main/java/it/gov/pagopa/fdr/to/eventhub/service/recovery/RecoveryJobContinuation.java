package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Cache applies to one invocation/day only. Lease checks remain uncached in the caller. */
final class RecoveryJobContinuation implements BooleanSupplier {
  private static final long INTERVAL = Duration.ofSeconds(1).toNanos();
  private final BooleanSupplier check;
  private final LongSupplier ticker;
  private long checkedAt;
  private boolean initialized;
  private boolean allowed;

  RecoveryJobContinuation(BooleanSupplier check) {
    this(check, System::nanoTime);
  }

  RecoveryJobContinuation(BooleanSupplier check, LongSupplier ticker) {
    this.check = Objects.requireNonNull(check);
    this.ticker = Objects.requireNonNull(ticker);
  }

  @Override
  public boolean getAsBoolean() {
    long now = ticker.getAsLong();
    if (!initialized || now - checkedAt >= INTERVAL) {
      allowed = check.getAsBoolean();
      checkedAt = now;
      initialized = true;
    }
    return allowed;
  }
}
