package it.gov.pagopa.fdr.to.eventhub.model.recovery;

import java.util.Objects;

/** Cursor advances only after every publication of a candidate has a known final outcome. */
public record RecoveryExecutionCheckpoint(
    RecoveryPublicationDiscoveryCheckpoint discovery,
    long examined,
    long absentSeen,
    long presentSeen,
    long unresolved,
    long publicationsExamined,
    long sent,
    long present,
    long uncertain,
    long lastFlowId) {

  public RecoveryExecutionCheckpoint {
    Objects.requireNonNull(discovery, "discovery is required");
    if (discovery.status() != RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED
        || examined < 0
        || examined > discovery.candidateCount()
        || absentSeen < 0
        || absentSeen > discovery.absentCandidateCount()
        || presentSeen < 0
        || presentSeen > discovery.presentCandidateCount()
        || unresolved < 0
        || unresolved > discovery.unresolvedCandidateCount()
        || examined != absentSeen + presentSeen + unresolved
        || publicationsExamined < 0
        || sent < 0
        || present < 0
        || uncertain < 0
        || publicationsExamined != sent + present + unresolved + uncertain
        || lastFlowId < 0
        || lastFlowId > discovery.lastFlowId()
        || (examined == 0) != (lastFlowId == 0)) {
      throw new IllegalArgumentException("Inconsistent execution checkpoint");
    }
  }
}
