package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import java.io.IOException;
import java.util.Objects;

public final class RecoveryPublicationSourceInspector {

  public record Inspection(
      RecoveryFlowCandidate candidate,
      RecoveryFdr3SourceVerifier.Result fdr3,
      RecoveryFdr1SourceResolver.Resolution fdr1) {

    public Inspection {
      Objects.requireNonNull(candidate, "candidate is required");
      Objects.requireNonNull(fdr3, "fdr3 is required");
      Objects.requireNonNull(fdr1, "fdr1 is required");
    }
  }

  private final RecoveryFdr3SourceVerifier fdr3Verifier;
  private final RecoveryFdr1SourceResolver fdr1Resolver;

  public RecoveryPublicationSourceInspector(
      RecoveryFdr3SourceVerifier fdr3Verifier,
      RecoveryFdr1SourceResolver fdr1Resolver) {

    this(fdr3Verifier, fdr1Resolver, null);
  }

  public RecoveryPublicationSourceInspector(
      RecoveryFdr3SourceVerifier fdr3Verifier,
      RecoveryFdr1SourceResolver fdr1Resolver,
      RecoveryFdr1ContentResolver contentResolver) {

    this.fdr3Verifier =
        Objects.requireNonNull(
            fdr3Verifier, "fdr3Verifier is required");

    this.fdr1Resolver =
        Objects.requireNonNull(
            fdr1Resolver, "fdr1Resolver is required");

    // The third parameter is retained for source compatibility; JSON now takes precedence.
  }

  public Inspection inspect(RecoveryFlowCandidate candidate)
      throws IOException {

    Objects.requireNonNull(candidate, "candidate is required");

    var fdr3 = fdr3Verifier.verify(candidate);
    // A verified revision-specific JSON is authoritative, regardless of elaborate.
    // Do not list/download XML blobs or let their errors block this candidate.
    if (!(fdr3 instanceof RecoveryFdr3SourceVerifier.BlobMissing)) {
      return new Inspection(candidate, fdr3, new RecoveryFdr1SourceResolver.NotRequired());
    }
    var fdr1 = fdr1Resolver.resolve(candidate);

    return new Inspection(candidate, fdr3, fdr1);
  }
}