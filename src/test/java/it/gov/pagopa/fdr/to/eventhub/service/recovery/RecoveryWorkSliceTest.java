package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RecoveryWorkSliceTest {
  @Test
  void shouldYieldAtSoftLimitAndClearInvocationState() {
    var ticker = new AtomicLong();
    try (var slice =
        new RecoveryWorkSlice(ticker::get, Duration.ofSeconds(1), Duration.ofSeconds(5))) {
      assertFalse(RecoveryWorkSlice.exhausted());
      ticker.set(Duration.ofSeconds(1).toNanos());
      assertThrows(RecoveryWorkSlice.Yield.class, RecoveryWorkSlice::yieldIfExhausted);
      assertDoesNotThrow(RecoveryWorkSlice::requireTimeRemaining);
      ticker.set(Duration.ofSeconds(5).toNanos());
      assertThrows(IllegalStateException.class, RecoveryWorkSlice::requireTimeRemaining);
    }
    assertFalse(RecoveryWorkSlice.exhausted());
    assertDoesNotThrow(RecoveryWorkSlice::requireTimeRemaining);
  }

  @Test
  void shouldCacheJobReadsForOneSecondButNeverCacheFailures() {
    var ticker = new AtomicLong();
    var reads = new java.util.concurrent.atomic.AtomicInteger();
    var continuation = new RecoveryJobContinuation(() -> reads.incrementAndGet() == 1, ticker::get);
    for (int i = 0; i < 1000; i++) assertTrue(continuation.getAsBoolean());
    assertEquals(1, reads.get());
    ticker.set(Duration.ofSeconds(1).toNanos());
    assertFalse(continuation.getAsBoolean());
    assertEquals(2, reads.get());
    var failure =
        new RecoveryJobContinuation(
            () -> {
              throw new IllegalStateException("outage");
            },
            ticker::get);
    assertThrows(IllegalStateException.class, failure::getAsBoolean);
    assertThrows(IllegalStateException.class, failure::getAsBoolean);
  }
}
