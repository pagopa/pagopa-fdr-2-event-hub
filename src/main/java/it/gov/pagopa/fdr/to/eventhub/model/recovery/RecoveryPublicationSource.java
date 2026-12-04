package it.gov.pagopa.fdr.to.eventhub.model.recovery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record RecoveryPublicationSource(
    RecoveryFlowCandidate candidate,
    RecoveryBlobSnapshot blob,
    SourceType sourceType,
    String sessionId,
    Instant eventFlowDate,
    Boolean sessionScoped) {

  public RecoveryPublicationSource(RecoveryFlowCandidate candidate, RecoveryBlobSnapshot blob,
      SourceType sourceType, String sessionId, Instant eventFlowDate) {
    this(candidate, blob, sourceType, sessionId, eventFlowDate, false);
  }

  public boolean hasSessionScope() {
    return Boolean.TRUE.equals(sessionScoped);
  }

  public RecoveryPublicationSource scopedToSession() {
    return new RecoveryPublicationSource(candidate, blob, sourceType, sessionId, eventFlowDate, true);
  }

  public boolean samePublicationAs(RecoveryPublicationSource other) {
    if (!hasSessionScope() || !other.hasSessionScope()) {
      return equals(other);
    }
    boolean sameIdentity = candidate.name().equals(other.candidate.name())
        && candidate.pspDomainId().equals(other.candidate.pspDomainId())
        && candidate.orgDomainId().equals(other.candidate.orgDomainId())
        && sessionId.equalsIgnoreCase(other.sessionId)
        && (candidate.flowDate().equals(other.candidate.flowDate())
            || sameVerifiedXmlSnapshot(other));
    if (!sameIdentity) return false;
    // A session identifies one publication even when encountered as JSON and XML.
    // Once persisted, its execution snapshot must be reused, never published twice.
    return sourceType != other.sourceType
        || (eventFlowDate.equals(other.eventFlowDate) && blob.equals(other.blob));
  }

  private boolean sameVerifiedXmlSnapshot(RecoveryPublicationSource other) {
    // One original XML can match multiple PostgreSQL revisions at second precision.
    // Its durable execution must remain reusable after the in-memory session set is lost.
    return sourceType == SourceType.FDR1_XML
        && other.sourceType == SourceType.FDR1_XML
        && candidate.flowDate().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
            .equals(other.candidate.flowDate().truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
        && eventFlowDate.equals(other.eventFlowDate)
        && blob.equals(other.blob);
  }

  public String executionRowKey() {
    if (!hasSessionScope()) {
      return String.format(java.util.Locale.ROOT, "EXECUTION_FLOW_%020d", candidate.flowId());
    }
    String identity = candidate.name() + "\n" + candidate.pspDomainId() + "\n"
        + candidate.orgDomainId() + "\n" + UUID.fromString(sessionId);
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
          .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return "EXECUTION_PUBLICATION_" + java.util.HexFormat.of().formatHex(digest);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required", e);
    }
  }

  public enum SourceType {
    FDR1_XML("fdr1-flows"),
    FDR3_JSON("fdr3-flows");

    private final String containerName;

    SourceType(String containerName) {
      this.containerName = containerName;
    }

    public String containerName() {
      return containerName;
    }
  }

  public RecoveryPublicationSource {
    sessionScoped = Boolean.TRUE.equals(sessionScoped);
    Objects.requireNonNull(candidate, "candidate is required");
    Objects.requireNonNull(blob, "blob is required");
    Objects.requireNonNull(sourceType, "sourceType is required");
    Objects.requireNonNull(sessionId, "sessionId is required");
    Objects.requireNonNull(eventFlowDate, "eventFlowDate is required");

    if (!sourceType.containerName().equals(blob.containerName())) {
      throw new IllegalArgumentException(
          "Source type and blob container do not match");
    }

    if (!UUID.fromString(sessionId)
        .toString()
        .equalsIgnoreCase(sessionId)) {
      throw new IllegalArgumentException(
          "sessionId must be a full UUID");
    }
  }
}