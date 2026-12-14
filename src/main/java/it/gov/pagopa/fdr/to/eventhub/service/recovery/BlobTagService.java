package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import com.azure.storage.blob.BlobClient;
import it.gov.pagopa.fdr.to.eventhub.client.AppInsightTelemetryClient;
import it.gov.pagopa.fdr.to.eventhub.util.ErrorCodes;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import it.gov.pagopa.fdr.to.eventhub.util.CommonUtil;

public class BlobTagService {

  public enum BlobProcessingStatus {
    PROCESSING,
    ERROR
  }

  @Getter
  @RequiredArgsConstructor
  public enum BlobTagName {

    PROCESSING_STATUS("processingStatus"),
    PROCESSING_UPDATED_AT("processingUpdatedAt"),
    PROCESSING_ATTEMPT("processingAttempt");

    private final String value;
  }

  private static final Logger logger =
      LoggerFactory.getLogger(BlobTagService.class);

  private static final String NOT_SET = "NOT_SET";

  private static final String FDR_SA_CONNECTION_STRING =
      "FDR_SA_CONNECTION_STRING";

  private final String fdr1Container =
      System.getenv().getOrDefault(
          "BLOB_STORAGE_FDR1_CONTAINER", "fdr1-flows");

  private final AppInsightTelemetryClient aiTelemetryClient;

  public BlobTagService(AppInsightTelemetryClient aiTelemetryClient) {
    this.aiTelemetryClient = aiTelemetryClient;
  }

  public void updateTags(
      BlobClient blobClient,
      BlobProcessingStatus status,
      String fdrType) {

    ErrorCodes errorCode = status == BlobProcessingStatus.PROCESSING
        ? ErrorCodes.FDR_TAG_E1
        : ErrorCodes.FDR_TAG_E2;

    try {
      Map<String, String> tags = getBlobTags(blobClient);

      String previousStatus =
          tags.get(BlobTagName.PROCESSING_STATUS.getValue());

      String previousAttempt =
          tags.get(BlobTagName.PROCESSING_ATTEMPT.getValue());

      int attempt = calculateAttempt(tags, status);

      tags.put(
          BlobTagName.PROCESSING_STATUS.getValue(),
          status.name()
      );

      tags.put(
          BlobTagName.PROCESSING_ATTEMPT.getValue(),
          String.valueOf(attempt)
      );

      tags.put(
          BlobTagName.PROCESSING_UPDATED_AT.getValue(),
          Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
      );

      blobClient.setTags(tags);

      logger.info(
          "[{}] Blob {} status transition: {} -> {}, attempt: {} -> {}",
          fdrType,
          blobClient.getBlobName(),
          previousStatus == null ? NOT_SET : previousStatus,
          status.name(),
          previousAttempt == null ? NOT_SET : previousAttempt,
          attempt
      );

    } catch (Exception e) {
      logger.error(
          "[{}] Tagging failed for blob {}",
          fdrType,
          blobClient.getBlobName(),
          e
      );

      sendTaggingAlert(errorCode, blobClient, fdrType, e);
    }
  }

  public void removeBlobProcessingTags(
      BlobClient blobClient,
      String fdrType) {

    try {
      Map<String, String> tags = getBlobTags(blobClient);

      String previousStatus =
          tags.get(BlobTagName.PROCESSING_STATUS.getValue());

      String previousAttempt =
          tags.get(BlobTagName.PROCESSING_ATTEMPT.getValue());

      String previousUpdatedAt =
          tags.get(BlobTagName.PROCESSING_UPDATED_AT.getValue());

      boolean changed =
          tags.remove(BlobTagName.PROCESSING_STATUS.getValue()) != null;

      changed |=
          tags.remove(BlobTagName.PROCESSING_UPDATED_AT.getValue()) != null;

      changed |=
          tags.remove(BlobTagName.PROCESSING_ATTEMPT.getValue()) != null;

      if (changed) {
        blobClient.setTags(tags);

        logger.info(
            "[{}] Processing tags removed from blob {}. "
            + "Previous status: {}, attempt: {}, updatedAt: {}",
            fdrType,
            blobClient.getBlobName(),
            previousStatus,
            previousAttempt,
            previousUpdatedAt
        );
      }

    } catch (Exception e) {
      logger.error(
          "[{}] Failed to remove processing tags from blob {}",
          fdrType,
          blobClient.getBlobName(),
          e
      );

      sendTaggingAlert(
          ErrorCodes.FDR_TAG_E3,
          blobClient,
          fdrType,
          e
      );
    }
  }

  private int calculateAttempt(
      Map<String, String> tags,
      BlobProcessingStatus status) {

    int currentAttempt = Integer.parseInt(
        tags.getOrDefault(
            BlobTagName.PROCESSING_ATTEMPT.getValue(),
            "0"
        )
    );

    return status == BlobProcessingStatus.PROCESSING
        ? currentAttempt + 1
        : currentAttempt;
  }

  private void sendTaggingAlert(
      ErrorCodes errorCode,
      BlobClient blobClient,
      String fdrType,
      Exception exception) {

    String exceptionDetails = String.format(
        "[%s] Tagging error [%s] - Blob: %s, Message: %s",
        fdrType,
        errorCode.getCode(),
        blobClient.getBlobName(),
        exception.getMessage()
    );

    try {
      aiTelemetryClient.createCustomEventForAlert(
          errorCode,
          exceptionDetails,
          exception
      );

    } catch (Exception telemetryException) {
      logger.error(
          "[{}] Failed to send tagging alert {} for blob {}",
          fdrType,
          errorCode.getCode(),
          blobClient.getBlobName(),
          telemetryException
      );
    }
  }

  private Map<String, String> getBlobTags(BlobClient blobClient) {
    return new HashMap<>(blobClient.getTags());
  }

  public void updateTags(
      String container,
      String fileName,
      BlobProcessingStatus status) {

    String fdrType = resolveFdrType(container);

    try {
      BlobClient blobClient =
          CommonUtil.getBlobClient(
              FDR_SA_CONNECTION_STRING, container, fileName);

      updateTags(blobClient, status, fdrType);

    } catch (Exception e) {
      logger.error(
          "[{}] Failed to update processing tags for blob {} in container {}",
          fdrType, fileName, container, e);
    }
  }

  public void removeBlobProcessingTags(
      String container,
      String fileName) {

    String fdrType = resolveFdrType(container);

    try {
      BlobClient blobClient =
          CommonUtil.getBlobClient(
              FDR_SA_CONNECTION_STRING, container, fileName);

      removeBlobProcessingTags(blobClient, fdrType);

    } catch (Exception e) {
      logger.error(
          "[{}] Failed to clean processing tags for blob {} in container {}",
          fdrType, fileName, container, e);
    }
  }

  private String resolveFdrType(String container) {
    return fdr1Container.equals(container) ? "FDR1" : "FDR3";
  }
}
