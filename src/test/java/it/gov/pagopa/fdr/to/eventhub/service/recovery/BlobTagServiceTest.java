package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.azure.storage.blob.BlobClient;
import it.gov.pagopa.fdr.to.eventhub.client.AppInsightTelemetryClient;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.BlobTagService.BlobProcessingStatus;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.BlobTagService.BlobTagName;
import it.gov.pagopa.fdr.to.eventhub.util.ErrorCodes;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlobTagServiceTest {

  private static final String STATUS =
      BlobTagName.PROCESSING_STATUS.getValue();

  private static final String ATTEMPT =
      BlobTagName.PROCESSING_ATTEMPT.getValue();

  private static final String UPDATED_AT =
      BlobTagName.PROCESSING_UPDATED_AT.getValue();

  private static final String FDR_TYPE = "FDR1";

  @Mock
  private BlobClient blobClient;

  @Mock
  private AppInsightTelemetryClient aiTelemetryClient;

  @Captor
  private ArgumentCaptor<Map<String, String>> tagsCaptor;

  private BlobTagService blobTagService;

  @BeforeEach
  void setUp() {
    blobTagService = new BlobTagService(aiTelemetryClient);
  }

  @Test
  void testUpdateTagsFirstAttempt() {

    when(blobClient.getTags()).thenReturn(Map.of());

    blobTagService.updateTags(
        blobClient,
        BlobProcessingStatus.PROCESSING,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    Map<String, String> tags = tagsCaptor.getValue();

    assertEquals("PROCESSING", tags.get(STATUS));
    assertEquals("1", tags.get(ATTEMPT));
    assertNotNull(tags.get(UPDATED_AT));

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testUpdateTagsShouldIncrementAttemptOnRetry() {

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "ERROR",
            ATTEMPT, "2"));

    blobTagService.updateTags(
        blobClient,
        BlobProcessingStatus.PROCESSING,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    Map<String, String> tags = tagsCaptor.getValue();

    assertEquals("PROCESSING", tags.get(STATUS));
    assertEquals("3", tags.get(ATTEMPT));

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testUpdateErrorTagsShouldNotIncrementAttempt() {

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "PROCESSING",
            ATTEMPT, "3"));

    blobTagService.updateTags(
        blobClient,
        BlobProcessingStatus.ERROR,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    Map<String, String> tags = tagsCaptor.getValue();

    assertEquals("ERROR", tags.get(STATUS));
    assertEquals("3", tags.get(ATTEMPT));

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testUpdateTagsShouldPreserveCustomTags() {

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "PENDING",
            ATTEMPT, "0",
            "customTag", "customValue"));

    blobTagService.updateTags(
        blobClient,
        BlobProcessingStatus.PROCESSING,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    Map<String, String> tags = tagsCaptor.getValue();

    assertEquals("PROCESSING", tags.get(STATUS));
    assertEquals("1", tags.get(ATTEMPT));
    assertEquals("customValue", tags.get("customTag"));
  }

  @Test
  void testUpdateTagsShouldSetUtcTimestamp() {

    when(blobClient.getTags()).thenReturn(Map.of());

    Instant before = Instant.now();

    blobTagService.updateTags(
        blobClient,
        BlobProcessingStatus.PROCESSING,
        FDR_TYPE);

    Instant after = Instant.now();

    verify(blobClient).setTags(tagsCaptor.capture());

    String timestamp = tagsCaptor.getValue().get(UPDATED_AT);

    assertNotNull(timestamp);
    assertTrue(timestamp.endsWith("Z"));

    Instant updatedAt = assertDoesNotThrow(
        () -> Instant.parse(timestamp));

    assertEquals(0, updatedAt.getNano());

    assertFalse(updatedAt.isBefore(
        before.truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));

    assertFalse(updatedAt.isAfter(after));
  }

  @Test
  void testRemoveBlobProcessingTags() {

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "PROCESSING",
            ATTEMPT, "1",
            UPDATED_AT, "2026-12-02T10:00:00Z"));

    blobTagService.removeBlobProcessingTags(
        blobClient,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    assertTrue(tagsCaptor.getValue().isEmpty());

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testRemoveBlobProcessingTagsShouldPreserveCustomTags() {

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "ERROR",
            ATTEMPT, "2",
            UPDATED_AT, "2026-12-02T10:00:00Z",
            "customTag", "customValue"));

    blobTagService.removeBlobProcessingTags(
        blobClient,
        FDR_TYPE);

    verify(blobClient).setTags(tagsCaptor.capture());

    Map<String, String> tags = tagsCaptor.getValue();

    assertFalse(tags.containsKey(STATUS));
    assertFalse(tags.containsKey(ATTEMPT));
    assertFalse(tags.containsKey(UPDATED_AT));

    assertEquals(
        Map.of("customTag", "customValue"),
        tags);

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testRemoveBlobProcessingTagsShouldSkipUpdateWhenTagsAreMissing() {

    when(blobClient.getTags()).thenReturn(
        Map.of("customTag", "customValue"));

    blobTagService.removeBlobProcessingTags(
        blobClient,
        FDR_TYPE);

    verify(blobClient).getTags();
    verify(blobClient, never()).setTags(anyMap());

    verifyNoInteractions(aiTelemetryClient);
  }

  @Test
  void testUpdateProcessingTagsFailureShouldSendFdrTagE1() {

    RuntimeException exception =
        new RuntimeException("Azure Storage tagging unavailable");

    when(blobClient.getTags()).thenThrow(exception);

    assertDoesNotThrow(
        () -> blobTagService.updateTags(
            blobClient,
            BlobProcessingStatus.PROCESSING,
            FDR_TYPE));

    verify(aiTelemetryClient).createCustomEventForAlert(
        eq(ErrorCodes.FDR_TAG_E1),
        anyString(),
        same(exception));

    verify(blobClient, never()).setTags(anyMap());
  }

  @Test
  void testUpdateErrorTagsFailureShouldSendFdrTagE2() {

    RuntimeException exception =
        new RuntimeException("Azure setTags failed");

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "PROCESSING",
            ATTEMPT, "1"));

    doThrow(exception)
        .when(blobClient).setTags(anyMap());

    assertDoesNotThrow(
        () -> blobTagService.updateTags(
            blobClient,
            BlobProcessingStatus.ERROR,
            FDR_TYPE));

    verify(aiTelemetryClient).createCustomEventForAlert(
        eq(ErrorCodes.FDR_TAG_E2),
        anyString(),
        same(exception));
  }

  @Test
  void testRemoveProcessingTagsFailureShouldSendFdrTagE3() {

    RuntimeException exception =
        new RuntimeException("Azure setTags failed");

    when(blobClient.getTags()).thenReturn(
        Map.of(
            STATUS, "PROCESSING",
            ATTEMPT, "1",
            UPDATED_AT, "2026-12-02T10:00:00Z"));

    doThrow(exception)
        .when(blobClient).setTags(anyMap());

    assertDoesNotThrow(
        () -> blobTagService.removeBlobProcessingTags(
            blobClient,
            FDR_TYPE));

    verify(aiTelemetryClient).createCustomEventForAlert(
        eq(ErrorCodes.FDR_TAG_E3),
        anyString(),
        same(exception));
  }

  @Test
  void testSendTaggingAlertFailureShouldNotPropagateException() {

    RuntimeException taggingException =
        new RuntimeException("Azure tagging error");

    when(blobClient.getTags()).thenThrow(taggingException);

    doThrow(new RuntimeException("Application Insights unavailable"))
        .when(aiTelemetryClient)
        .createCustomEventForAlert(
            eq(ErrorCodes.FDR_TAG_E1),
            anyString(),
            same(taggingException));

    assertDoesNotThrow(
        () -> blobTagService.updateTags(
            blobClient,
            BlobProcessingStatus.PROCESSING,
            FDR_TYPE));

    verify(aiTelemetryClient).createCustomEventForAlert(
        eq(ErrorCodes.FDR_TAG_E1),
        anyString(),
        same(taggingException));
  }
}