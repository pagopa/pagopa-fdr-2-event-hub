package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import it.gov.pagopa.fdr.to.eventhub.exception.recovery.RecoveryJobStateConflictException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryJob;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryJobStatus;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryJobRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryJobTableMapper;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryCheckpointTableMapper;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.StoredRecoveryJob;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RecoveryRangeFailuresTest {
  private static final UUID JOB_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
  private static final LocalDate DAY = LocalDate.of(2026, 10, 6);
  private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
  private static final Runnable HELD = () -> {};
  private final RecoveryJobRepository repository = mock(RecoveryJobRepository.class);
  private final RecoveryJobTableMapper mapper = RecoveryJobTableMapper.forPublicationDiscovery();
  private final AtomicReference<RecoveryJob> stored = new AtomicReference<>();

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRetainEarlierFailureAcrossPauseSerializationAndSuccessfulFinalDay(boolean dryRun) {
    initialize(dryRun, DAY.plusDays(1));
    completeDay(DAY, dryRun, true);
    assertEquals(RecoveryJobStatus.RUNNING, stored.get().status());
    assertEquals(DAY.plusDays(1), stored.get().nextDate());
    assertTrue(stored.get().hasFailures());

    var lifecycle = new RecoveryJobService(repository, CLOCK);
    lifecycle.pause(JOB_ID);
    new RecoveryJobWorkerStateService(repository, CLOCK).acknowledgePause(JOB_ID, HELD);
    assertEquals(RecoveryJobStatus.PAUSED, stored.get().status());
    assertTrue(stored.get().hasFailures());
    lifecycle.resume(JOB_ID);
    new RecoveryJobWorkerStateService(repository, CLOCK).tryStart(JOB_ID, HELD);

    // New service instances and a storage round trip on every update simulate a new worker turn.
    completeDay(DAY.plusDays(1), dryRun, false);
    assertEquals(RecoveryJobStatus.COMPLETED_WITH_FAILED, stored.get().status());
    assertEquals(DAY.plusDays(2), stored.get().nextDate());
    assertTrue(stored.get().hasFailures());
    assertThrows(RecoveryJobStateConflictException.class, () -> lifecycle.resume(JOB_ID));
    assertThrows(RecoveryJobStateConflictException.class, () -> lifecycle.pause(JOB_ID));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldCompleteSingleUnresolvedDayWithFailures(boolean dryRun) {
    initialize(dryRun, DAY);
    completeDay(DAY, dryRun, true);
    assertEquals(RecoveryJobStatus.COMPLETED_WITH_FAILED, stored.get().status());
    assertEquals(DAY.plusDays(1), stored.get().nextDate());
  }

  @Test
  void shouldKeepUncertainSendsBlockingEvenAfterAnEarlierUnresolvedDay() {
    initialize(false, DAY.plusDays(1));
    completeDay(DAY, false, true);
    var result = new RecoveryPublicationExecutionDayService.DayResult(
        JOB_ID, DAY.plusDays(1), RecoveryPublicationExecutionDayService.Status.BLOCKED_UNCERTAIN,
        1, 0, 0, 0, 1, 10);
    new RecoveryExecutionJobWorkerStateService(repository, CLOCK).apply(result, HELD);
    assertEquals(RecoveryJobStatus.FAILED, stored.get().status());
    assertEquals(DAY.plusDays(1), stored.get().nextDate());
    assertTrue(stored.get().hasFailures());
  }

  @Test
  void shouldReadLegacyJobWithoutFailureFlagButKeepOtherFieldsRequired() throws Exception {
    var current = new RecoveryJob(JOB_ID, DAY, DAY, false, RecoveryJobStatus.RUNNING, DAY, NOW, NOW);
    var entity = mapper.toEntity(current);
    String json = (String) entity.getProperty("JobJson");
    var treeMapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var node = (com.fasterxml.jackson.databind.node.ObjectNode) treeMapper.readTree(json);
    node.remove("hasFailures");
    entity.addProperty("JobJson", treeMapper.writeValueAsString(node));
    assertFalse(mapper.toJob(entity).hasFailures());
    node.remove("dryRun");
    entity.addProperty("JobJson", treeMapper.writeValueAsString(node));
    assertThrows(IllegalArgumentException.class, () -> mapper.toJob(entity));
  }

  @Test
  void shouldPersistCompletedDiscoveryWithFailuresAndRemainIdempotent() {
    var completed = checkpoint(DAY, true);
    assertTrue(completed.completed());
    assertEquals(RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED_WITH_FAILED, completed.status());
    var checkpoints = new RecoveryPublicationDiscoveryCheckpointTableMapper();
    assertEquals(completed, checkpoints.toCheckpoint(checkpoints.toEntity(completed)));
    assertEquals(completed, completed.completeDiscovery());
  }

  @Test
  void shouldAcceptLegacyCompletedDiscoveryWithUnresolvedItems() {
    var legacy = new RecoveryPublicationDiscoveryCheckpoint(JOB_ID, DAY, 10, 1, 0, 0, 1, 1,
        RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED);
    assertTrue(legacy.completed());
    initialize(true, DAY);
    new RecoveryJobWorkerStateService(repository, CLOCK).completeDryRunDay(legacy, HELD);
    assertEquals(RecoveryJobStatus.COMPLETED_WITH_FAILED, stored.get().status());
  }

  @Test
  void shouldRejectCompletedWithFailuresResultThatAlsoContainsAnUncertainSend() {
    var invalid = new RecoveryPublicationExecutionDayService.DayResult(JOB_ID, DAY,
        RecoveryPublicationExecutionDayService.Status.COMPLETED_WITH_FAILED, 2, 0, 0, 1, 1, 10);
    var states = new RecoveryExecutionJobWorkerStateService(repository, CLOCK);
    assertThrows(IllegalArgumentException.class, () -> states.apply(invalid, HELD));
  }

  private void initialize(boolean dryRun, LocalDate dateTo) {
    stored.set(new RecoveryJob(JOB_ID, DAY, dateTo, dryRun, RecoveryJobStatus.RUNNING, DAY, NOW, NOW));
    when(repository.find(JOB_ID)).thenAnswer(call -> Optional.of(new StoredRecoveryJob(stored.get(), "etag")));
    doAnswer(call -> {
      var job = call.getArgument(0, RecoveryJob.class);
      stored.set(mapper.toJob(mapper.toEntity(job)));
      return null;
    }).when(repository).update(any(), anyString());
  }

  private void completeDay(LocalDate day, boolean dryRun, boolean unresolved) {
    if (dryRun) {
      new RecoveryJobWorkerStateService(repository, CLOCK).completeDryRunDay(checkpoint(day, unresolved), HELD);
    } else {
      var status = unresolved ? RecoveryPublicationExecutionDayService.Status.COMPLETED_WITH_FAILED
          : RecoveryPublicationExecutionDayService.Status.COMPLETED;
      // Two successful sends are retained even when another candidate remains unresolved.
      var result = new RecoveryPublicationExecutionDayService.DayResult(JOB_ID, day, status,
          unresolved ? 3 : 2, 2, 0, unresolved ? 1 : 0, 0, 10);
      new RecoveryExecutionJobWorkerStateService(repository, CLOCK).apply(result, HELD);
    }
  }

  private static RecoveryPublicationDiscoveryCheckpoint checkpoint(LocalDate day, boolean unresolved) {
    return new RecoveryPublicationDiscoveryCheckpoint(JOB_ID, day, 10, 1, 0,
        unresolved ? 0 : 1, unresolved ? 1 : 0, 1,
        RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERING).completeDiscovery();
  }
}
