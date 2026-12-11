package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import it.gov.pagopa.fdr.to.eventhub.exception.recovery.RecoveryCandidateLimitException;
import it.gov.pagopa.fdr.to.eventhub.exception.recovery.RecoveryContentSizeException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryBlobSnapshot;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryItem;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryFdr1BlobRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryFlowRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryCheckpointRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryItemRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.StoredRecoveryPublicationDiscoveryCheckpoint;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class RecoveryPersistedPublicationDiscoveryServiceTest {

  private static final UUID JOB_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");

  private static final LocalDate DAY = LocalDate.of(2026, 10, 1);

  private final RecoveryFlowRepository flows =
      mock(RecoveryFlowRepository.class);

  private final RecoveryPublicationPageService pages =
      mock(RecoveryPublicationPageService.class);

  private final RecoveryPublicationDiscoveryCheckpointRepository checkpoints =
      mock(RecoveryPublicationDiscoveryCheckpointRepository.class);

  private final Runnable ownership = mock(Runnable.class);

  private final RecoveryPersistedPublicationDiscoveryService service =
      new RecoveryPersistedPublicationDiscoveryService(
          flows, pages, checkpoints, 2);

  private final RecoveryPublicationDiscoveryCheckpoint initial =
      RecoveryPublicationDiscoveryCheckpoint.start(JOB_ID, DAY);

  private final List<RecoveryFlowCandidate> page =
      List.of(candidate(1L), candidate(2L));

  private final List<RecoveryPublicationDiscoveryItem> saved =
      List.of(item(candidate(1L)), item(candidate(2L)));

  @Test
  void shouldCheckpointInspectedPrefixBeforeYieldingAndResumeFromIt() throws Exception {
    var ticker = new java.util.concurrent.atomic.AtomicLong();
    var prefix = saved.subList(0, 1);
    var advanced = initial.afterSavedPage(prefix);
    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "old")), Optional.of(stored(advanced, "new")));
    when(flows.findPage(DAY, 0, 2)).thenReturn(page);
    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenAnswer(
            invocation -> {
              ticker.set(java.time.Duration.ofSeconds(1).toNanos());
              return prefix;
            });
    try (var slice =
        new RecoveryWorkSlice(
            ticker::get, java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(5))) {
      assertThrows(
          RecoveryWorkSlice.Yield.class,
          () -> service.discover(JOB_ID, DAY, () -> true, ownership));
    }
    verify(checkpoints).update(advanced, "old");
    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(
            Optional.of(stored(advanced, "new")),
            Optional.of(stored(advanced.completeDiscovery(), "done")));
    when(flows.findPage(DAY, 1, 2)).thenReturn(List.of());
    assertEquals(
        advanced.completeDiscovery(), service.discover(JOB_ID, DAY, () -> true, ownership));
    verify(flows).findPage(DAY, 1, 2);
  }

  @Test
  void shouldCountOnceBeforeCreatingTheDayAndReuseTheSavedTotal() throws Exception {
    var counted = initial.withTotalCandidateCount(188L);
    when(checkpoints.find(JOB_ID, DAY)).thenReturn(Optional.empty())
        .thenReturn(Optional.of(stored(counted, "etag")));
    when(flows.countCandidates(DAY)).thenReturn(188L);
    var serviceWithCount = new RecoveryPersistedPublicationDiscoveryService(
        flows, pages, checkpoints, 2, true);
    assertEquals(188L, serviceWithCount.discover(JOB_ID, DAY, () -> false, ownership).totalCandidateCount());
    assertEquals(188L, serviceWithCount.discover(JOB_ID, DAY, () -> false, ownership).totalCandidateCount());
    verify(flows, times(1)).countCandidates(DAY);
    verify(checkpoints).create(counted);
  }

  @Test
  void shouldKeepRecoveryAvailableWhenOptionalCountTimesOut() throws Exception {
    when(checkpoints.find(JOB_ID, DAY)).thenReturn(Optional.empty())
        .thenReturn(Optional.of(stored(initial, "etag")));
    when(flows.countCandidates(DAY)).thenThrow(new java.sql.SQLTimeoutException("count timeout"));
    var serviceWithCount = new RecoveryPersistedPublicationDiscoveryService(
        flows, pages, checkpoints, 2, true);
    org.junit.jupiter.api.Assertions.assertNull(
        serviceWithCount.discover(JOB_ID, DAY, () -> false, ownership).totalCandidateCount());
    verify(checkpoints).create(initial);
  }

  @Test
  void shouldCreateMissingCheckpointAndCompleteEmptyDay()
      throws Exception {

    var completed = initial.completeDiscovery();

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(completed, "etag-1")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(List.of());

    var result =
        service.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(completed, result);

    verify(checkpoints).create(initial);
    verify(checkpoints).update(completed, "etag-0");
    verifyNoInteractions(pages);
  }

  @Test
  void shouldSavePageBeforeAdvancingCheckpointAndCompleteDay()
      throws Exception {

    var next = initial.afterSavedPage(saved);
    var completed = next.completeDiscovery();

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(next, "etag-1")))
        .thenReturn(Optional.of(stored(completed, "etag-2")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);
    when(flows.findPage(DAY, 2L, 2)).thenReturn(List.of());

    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenReturn(saved);

    var result =
        service.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(completed, result);
    assertEquals(2L, result.candidateCount());
    assertEquals(2L, result.unresolvedCandidateCount());

    var order = inOrder(flows, pages, checkpoints);

    order.verify(checkpoints).find(JOB_ID, DAY);
    order.verify(flows).findPage(DAY, 0L, 2);
    order.verify(pages).process(JOB_ID, DAY, page, ownership);
    order.verify(checkpoints).update(next, "etag-0");
    order.verify(checkpoints).find(JOB_ID, DAY);
    order.verify(flows).findPage(DAY, 2L, 2);
    order.verify(checkpoints).update(completed, "etag-1");
    order.verify(checkpoints).find(JOB_ID, DAY);
  }

  @Test
  void shouldPauseAfterSavingAndCheckpointingPage()
      throws Exception {

    var next = initial.afterSavedPage(saved);
    var continuation = mock(BooleanSupplier.class);

    when(continuation.getAsBoolean())
        .thenReturn(true, true, false);

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(next, "etag-1")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);

    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenReturn(saved);

    var result =
        service.discover(JOB_ID, DAY, continuation, ownership);

    assertEquals(next, result);

    verify(flows).findPage(DAY, 0L, 2);
    verifyNoMoreInteractions(flows);
  }

  @Test
  void shouldSkipCompletedDay() throws Exception {
    var completed = initial.completeDiscovery();

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(completed, "etag-0")));

    var result =
        service.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(completed, result);
    verifyNoInteractions(flows, pages);

    verify(checkpoints).find(JOB_ID, DAY);
    verifyNoMoreInteractions(checkpoints);
  }

  @Test
  void shouldNotAdvanceWhenPageProcessingFails() throws Exception {
    var failure = new IOException("Cannot process page");

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);

    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenThrow(failure);

    var actual =
        assertThrows(
            IOException.class,
            () -> service.discover(
                JOB_ID, DAY, () -> true, ownership));

    assertSame(failure, actual);

    verify(checkpoints).find(JOB_ID, DAY);
    verifyNoMoreInteractions(checkpoints);
  }

  @Test
  void shouldResumeFromOldCursorAfterCheckpointUpdateFailure()
      throws Exception {

    var next = initial.afterSavedPage(saved);
    var completed = next.completeDiscovery();
    var failure = new IllegalStateException("Checkpoint update failed");

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(next, "etag-1")))
        .thenReturn(Optional.of(stored(completed, "etag-2")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);
    when(flows.findPage(DAY, 2L, 2)).thenReturn(List.of());

    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenReturn(saved);

    doThrow(failure)
        .doNothing()
        .when(checkpoints)
        .update(next, "etag-0");

    var actual =
        assertThrows(
            IllegalStateException.class,
            () -> service.discover(
                JOB_ID, DAY, () -> true, ownership));

    assertSame(failure, actual);

    var resumed =
        service.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(completed, resumed);
    assertEquals(2L, resumed.candidateCount());
    assertEquals(2L, resumed.unresolvedCandidateCount());

    verify(flows, times(2)).findPage(DAY, 0L, 2);
    verify(pages, times(2)).process(JOB_ID, DAY, page, ownership);
  }

  @Test
  void shouldRejectIdsBeforeCheckpointBeforeSaving() throws Exception {
    var current =
        initial.afterSavedPage(
            List.of(item(candidate(5L))));

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(current, "etag-0")));

    when(flows.findPage(DAY, 5L, 2))
        .thenReturn(List.of(candidate(4L)));

    assertThrows(
        IllegalStateException.class,
        () -> service.discover(
            JOB_ID, DAY, () -> true, ownership));

    verifyNoInteractions(pages);

    verify(checkpoints).find(JOB_ID, DAY);
    verifyNoMoreInteractions(checkpoints);
  }

  @Test
  void shouldRejectIncompleteSavedPageBeforeCheckpointUpdate()
      throws Exception {

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);

    when(pages.process(JOB_ID, DAY, page, ownership))
        .thenReturn(List.of(saved.get(0)));

    assertThrows(
        IllegalStateException.class,
        () -> service.discover(
            JOB_ID, DAY, () -> true, ownership));

    verify(checkpoints).find(JOB_ID, DAY);
    verifyNoMoreInteractions(checkpoints);
  }

  @Test
  void shouldStopBeforeCheckpointUpdateWhenLeaseIsLost()
      throws Exception {

    var owned = new AtomicBoolean(true);

    Runnable guard = () -> {
      if (!owned.get()) {
        throw new IllegalStateException("Lease ownership lost");
      }
    };

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(page);

    when(pages.process(JOB_ID, DAY, page, guard))
        .thenAnswer(invocation -> {
          owned.set(false);
          return saved;
        });

    assertThrows(
        IllegalStateException.class,
        () -> service.discover(JOB_ID, DAY, () -> true, guard));

    verify(checkpoints).find(JOB_ID, DAY);
    verifyNoMoreInteractions(checkpoints);
  }

  @ParameterizedTest
  @ValueSource(ints = {500, 5000, 10000})
  void shouldCheckpointAllCandidatesAsOneSqlPage(int size) throws Exception {
    var largePage = java.util.stream.IntStream.rangeClosed(1, size)
        .mapToObj(i -> candidate(i)).toList();
    var largeSaved = largePage.stream()
        .map(RecoveryPersistedPublicationDiscoveryServiceTest::item).toList();
    var next = initial.afterSavedPage(largeSaved);
    var completed = next.completeDiscovery();
    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(next, "etag-1")))
        .thenReturn(Optional.of(stored(completed, "etag-2")));
    when(flows.findPage(DAY, 0L, size)).thenReturn(largePage);
    when(flows.findPage(DAY, (long) size, size)).thenReturn(List.of());
    when(pages.process(JOB_ID, DAY, largePage, ownership)).thenReturn(largeSaved);
    var largeService = new RecoveryPersistedPublicationDiscoveryService(
        flows, pages, checkpoints, size);
    assertEquals(completed, largeService.discover(JOB_ID, DAY, () -> true, ownership));
    verify(checkpoints).update(next, "etag-0");
    verify(checkpoints).update(completed, "etag-1");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 10001})
  void shouldRejectInvalidPageSize(int pageSize) {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new RecoveryPersistedPublicationDiscoveryService(
                flows, pages, checkpoints, pageSize));
  }

  @ParameterizedTest
  @EnumSource(RecoveryContentSizeException.Stage.class)
  void shouldPersistSizeFailureAndContinueToNextPage(
      RecoveryContentSizeException.Stage stage) throws Exception {

    var first = page.get(0);
    var second = page.get(1);

    var firstPage = List.of(first);
    var secondPage = List.of(second);

    var oversizedBlob = new RecoveryBlobSnapshot(
        "fdr1-flows",
        "flow-1_original.xml.zip",
        "\"xml-etag\"",
        100L,
        Map.of());

    var failure = new RecoveryContentSizeException(
        stage, 1024L, 1025L);

    var evidence = new RecoveryPublicationSourceInspector.Inspection(
        first,
        new RecoveryFdr3SourceVerifier.BlobMissing(first),
        new RecoveryFdr1SourceResolver.Unresolved(
            RecoveryFdr1SourceResolver.UnresolvedReason.SIZE_LIMIT_EXCEEDED,
            List.of(
                new RecoveryFdr1SourceVerifier.SizeLimitExceeded(
                    first, oversizedBlob, failure))));

    var firstResult = new RecoveryPublicationBatchService.Unresolved(
        new RecoveryPublicationSourceSelector.Unresolved(
            RecoveryPublicationSourceSelector.UnresolvedReason.XML_UNRESOLVED,
            evidence));

    var secondSource = new RecoveryPublicationSource(
        second,
        new RecoveryBlobSnapshot(
            "fdr3-flows",
            second.blobName(),
            "\"json-etag\"",
            100L,
            Map.of()),
        RecoveryPublicationSource.SourceType.FDR3_JSON,
        "6ecc100f-cd56-422d-815b-8243edc81a84",
        Instant.parse("2026-10-05T10:31:35Z"));

    var secondResult = new RecoveryPublicationBatchService.Compared(
        new RecoveryPublicationPresenceIndex.Comparison(
            DAY,
            secondSource,
            RecoveryPublicationPresenceIndex.Presence.ABSENT,
            0L));

    var factory = new RecoveryPublicationDiscoveryItemFactory();
    var firstItem = factory.create(JOB_ID, DAY, firstResult);
    var secondItem = factory.create(JOB_ID, DAY, secondResult);

    var items =
        mock(RecoveryPublicationDiscoveryItemRepository.class);

    var batch =
        mock(RecoveryPublicationBatchService.class);

    when(items.findForPage(JOB_ID, DAY, firstPage))
        .thenReturn(Map.of());

    when(items.findForPage(JOB_ID, DAY, secondPage))
        .thenReturn(Map.of());

    when(batch.compare(DAY, firstPage))
        .thenReturn(List.of(firstResult));

    when(batch.compare(DAY, secondPage))
        .thenReturn(List.of(secondResult));

    when(items.createOrRead(firstItem))
        .thenReturn(
            new RecoveryPublicationDiscoveryItemRepository.SaveResult(
                RecoveryPublicationDiscoveryItemRepository.SaveStatus.CREATED,
                firstItem));

    when(items.createOrRead(secondItem))
        .thenReturn(
            new RecoveryPublicationDiscoveryItemRepository.SaveResult(
                RecoveryPublicationDiscoveryItemRepository.SaveStatus.CREATED,
                secondItem));

    var afterFirst = initial.afterSavedPage(List.of(firstItem));
    var afterSecond = afterFirst.afterSavedPage(List.of(secondItem));
    var completed = afterSecond.completeDiscovery();

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(afterFirst, "etag-1")))
        .thenReturn(Optional.of(stored(afterSecond, "etag-2")))
        .thenReturn(Optional.of(stored(completed, "etag-3")));

    when(flows.findPage(DAY, 0L, 2)).thenReturn(firstPage);
    when(flows.findPage(DAY, first.flowId(), 2)).thenReturn(secondPage);
    when(flows.findPage(DAY, second.flowId(), 2)).thenReturn(List.of());

    var discovery = new RecoveryPersistedPublicationDiscoveryService(
        flows,
        new RecoveryPublicationPageService(items, batch, factory),
        checkpoints,
        2);

    var result =
        discovery.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(
        RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED_WITH_FAILED,
        result.status());

    assertEquals(2L, result.candidateCount());
    assertEquals(1L, result.unresolvedCandidateCount());
    assertEquals(1L, result.absentCandidateCount());
    assertEquals(second.flowId(), result.lastFlowId());

    var order = inOrder(items, checkpoints, flows);

    order.verify(items).createOrRead(firstItem);
    order.verify(checkpoints).update(afterFirst, "etag-0");
    order.verify(flows).findPage(DAY, first.flowId(), 2);
    order.verify(items).createOrRead(secondItem);
    order.verify(checkpoints).update(afterSecond, "etag-1");
    order.verify(flows).findPage(DAY, second.flowId(), 2);
    order.verify(checkpoints).update(completed, "etag-2");

    verify(batch, times(1)).compare(DAY, firstPage);
    verify(batch, times(1)).compare(DAY, secondPage);
  }

  @Test
  void shouldPersistCandidateLimitFailureAndContinueToNextPage()
      throws Exception {

    var first = page.get(0);
    var second = page.get(1);

    var firstPage = List.of(first);
    var secondPage = List.of(second);

    var xmlBlobs = mock(RecoveryFdr1BlobRepository.class);
    var xmlVerifier = mock(RecoveryFdr1SourceVerifier.class);
    var jsonVerifier = mock(RecoveryFdr3SourceVerifier.class);
    var presence = mock(RecoveryPublicationPresenceService.class);
    var items = mock(RecoveryPublicationDiscoveryItemRepository.class);

    var xmlResolver =
        new RecoveryFdr1SourceResolver(xmlBlobs, xmlVerifier);

    var sourceMapper =
        new RecoveryPublicationSourceMapper(
            new RecoveryFdr1DateNormalizer());

    var sourceInspector =
        new RecoveryPublicationSourceInspector(
            jsonVerifier, xmlResolver);

    var sourceSelector =
        new RecoveryPublicationSourceSelector(sourceMapper);

    var batch =
        new RecoveryPublicationBatchService(
            sourceInspector, sourceSelector, presence);

    var factory = new RecoveryPublicationDiscoveryItemFactory();

    // First flow: the FDR1 listing exceeds the limit.
    when(jsonVerifier.verify(first))
        .thenReturn(
            new RecoveryFdr3SourceVerifier.BlobMissing(first));

    when(xmlBlobs.listCandidates(first))
        .thenThrow(
            new RecoveryCandidateLimitException(
                first.flowId(), 20, 21));

    // Second flow: Original JSON verified, no XML candidate.
    var secondBlob =
        new RecoveryBlobSnapshot(
            "fdr3-flows",
            second.blobName(),
            "\"json-etag\"",
            100L,
            Map.of());

    var secondJson =
        new RecoveryFdr3SourceVerifier.Verified(
            second,
            secondBlob,
            new RecoveryFdr3BlobMetadataInspector.Valid(
                "6ecc100f-cd56-422d-815b-8243edc81a84",
                true),
            new RecoveryFdr3IdentityReader.Identity(
                second.name(),
                second.revision(),
                second.pspDomainId(),
                second.orgDomainId(),
                Instant.parse("2026-10-05T10:31:35Z")));

    when(jsonVerifier.verify(second)).thenReturn(secondJson);
    when(xmlBlobs.listCandidates(second)).thenReturn(List.of());

    var secondSource = sourceMapper.map(secondJson).scopedToSession();

    var secondComparison =
        new RecoveryPublicationPresenceIndex.Comparison(
            DAY,
            secondSource,
            RecoveryPublicationPresenceIndex.Presence.ABSENT,
            0L);

    when(presence.compare(DAY, List.of(secondSource)))
        .thenReturn(List.of(secondComparison));

    // Expected results to be saved.
    var firstEvidence =
        new RecoveryPublicationSourceInspector.Inspection(
            first,
            new RecoveryFdr3SourceVerifier.BlobMissing(first),
            new RecoveryFdr1SourceResolver.Unresolved(
                RecoveryFdr1SourceResolver.UnresolvedReason
                    .CANDIDATE_LIMIT_EXCEEDED,
                List.of(),
                Map.of(
                    "candidateLimit", "20",
                    "observedCandidatesAtLeast", "21")));

    var firstItem =
        factory.create(
            JOB_ID,
            DAY,
            new RecoveryPublicationBatchService.Unresolved(
                new RecoveryPublicationSourceSelector.Unresolved(
                    RecoveryPublicationSourceSelector.UnresolvedReason
                        .XML_UNRESOLVED,
                    firstEvidence)));

    var secondItem =
        factory.create(
            JOB_ID,
            DAY,
            new RecoveryPublicationBatchService.Compared(
                secondComparison));

    when(items.findForPage(JOB_ID, DAY, firstPage))
        .thenReturn(Map.of());

    when(items.findForPage(JOB_ID, DAY, secondPage))
        .thenReturn(Map.of());

    when(items.createOrRead(firstItem))
        .thenReturn(
            new RecoveryPublicationDiscoveryItemRepository.SaveResult(
                RecoveryPublicationDiscoveryItemRepository.SaveStatus.CREATED,
                firstItem));

    when(items.createOrRead(secondItem))
        .thenReturn(
            new RecoveryPublicationDiscoveryItemRepository.SaveResult(
                RecoveryPublicationDiscoveryItemRepository.SaveStatus.CREATED,
                secondItem));

    var afterFirst =
        initial.afterSavedPage(List.of(firstItem));

    var afterSecond =
        afterFirst.afterSavedPage(List.of(secondItem));

    var completed = afterSecond.completeDiscovery();

    when(checkpoints.find(JOB_ID, DAY))
        .thenReturn(Optional.of(stored(initial, "etag-0")))
        .thenReturn(Optional.of(stored(afterFirst, "etag-1")))
        .thenReturn(Optional.of(stored(afterSecond, "etag-2")))
        .thenReturn(Optional.of(stored(completed, "etag-3")));

    when(flows.findPage(DAY, 0L, 2))
        .thenReturn(firstPage);

    when(flows.findPage(DAY, first.flowId(), 2))
        .thenReturn(secondPage);

    when(flows.findPage(DAY, second.flowId(), 2))
        .thenReturn(List.of());

    var discovery =
        new RecoveryPersistedPublicationDiscoveryService(
            flows,
            new RecoveryPublicationPageService(items, batch, factory),
            checkpoints,
            2);

    var result =
        discovery.discover(JOB_ID, DAY, () -> true, ownership);

    assertEquals(completed, result);

    assertEquals(
        RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED_WITH_FAILED,
        result.status());

    assertEquals(2L, result.candidateCount());
    assertEquals(1L, result.unresolvedCandidateCount());
    assertEquals(1L, result.absentCandidateCount());
    assertEquals(0L, result.presentCandidateCount());
    assertEquals(2L, result.pageCount());
    assertEquals(second.flowId(), result.lastFlowId());

    // First the item is saved, then the checkpoint, then the next page is read.
    var order = inOrder(items, checkpoints, flows);

    order.verify(items).createOrRead(firstItem);
    order.verify(checkpoints).update(afterFirst, "etag-0");
    order.verify(flows).findPage(DAY, first.flowId(), 2);

    order.verify(items).createOrRead(secondItem);
    order.verify(checkpoints).update(afterSecond, "etag-1");
    order.verify(flows).findPage(DAY, second.flowId(), 2);

    order.verify(checkpoints).update(completed, "etag-2");

    verify(xmlBlobs, times(1)).listCandidates(first);
    verify(xmlBlobs, times(1)).listCandidates(second);

    verify(presence, times(1))
        .compare(DAY, List.of(secondSource));

    verifyNoMoreInteractions(presence);
    verifyNoInteractions(xmlVerifier);
  }

  private static StoredRecoveryPublicationDiscoveryCheckpoint stored(
      RecoveryPublicationDiscoveryCheckpoint checkpoint,
      String etag) {

    return new StoredRecoveryPublicationDiscoveryCheckpoint(
        checkpoint, etag);
  }

  private static RecoveryPublicationDiscoveryItem item(
      RecoveryFlowCandidate candidate) {

    return new RecoveryPublicationDiscoveryItem(
        JOB_ID,
        DAY,
        candidate,
        new RecoveryPublicationDiscoveryItem.Unresolved(
            "ORIGIN_UNDETERMINED", Map.of()));
  }

  private static RecoveryFlowCandidate candidate(long flowId) {
    return new RecoveryFlowCandidate(
        flowId,
        "flow-1",
        1L,
        "psp-1",
        "org-1",
        LocalDateTime.parse("2026-10-05T10:31:35"));
  }
}
