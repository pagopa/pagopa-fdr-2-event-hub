package it.gov.pagopa.fdr.to.eventhub.model.recovery;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public record RecoveryPublicationDiscoveryItem(
    UUID jobId,
    LocalDate day,
    RecoveryFlowCandidate candidate,
    Outcome outcome) {

  public enum Status {
    ABSENT,
    PRESENT_UNVERIFIED,
    UNRESOLVED
  }

  public sealed interface Outcome permits Compared, Unresolved, Publications {
    Status status();
  }

  public record Compared(
      RecoveryPublicationSource source,
      Status status,
      long presentRows) implements Outcome {

    public Compared {
      Objects.requireNonNull(source, "source is required");
      Objects.requireNonNull(status, "status is required");

      if (status == Status.UNRESOLVED) {
        throw new IllegalArgumentException(
            "Compared outcome cannot have UNRESOLVED status");
      }

      if (presentRows < 0) {
        throw new IllegalArgumentException(
            "presentRows must not be negative");
      }

      if (status == Status.ABSENT && presentRows != 0) {
        throw new IllegalArgumentException(
            "An absent publication must have zero presentRows");
      }

      if (status == Status.PRESENT_UNVERIFIED && presentRows == 0) {
        throw new IllegalArgumentException(
            "A present publication must have positive presentRows");
      }
    }
  }

  public record Publications(java.util.List<Compared> publications) implements Outcome {
    public Publications {
      publications = java.util.List.copyOf(publications);
      if (publications.isEmpty()) throw new IllegalArgumentException("Publications are required");
      var sessions = new java.util.HashSet<UUID>();
      for (var publication : publications) {
        if (!publication.source().hasSessionScope()
            || !sessions.add(UUID.fromString(publication.source().sessionId()))) {
          throw new IllegalArgumentException("XML fallback publications require distinct sessions");
        }
      }
    }

    @Override
    public Status status() {
      return publications.stream().anyMatch(p -> p.status() == Status.ABSENT)
          ? Status.ABSENT : Status.PRESENT_UNVERIFIED;
    }
  }

  public record Unresolved(
      String reason,
      Map<String, String> details) implements Outcome {

    public Unresolved {
      if (reason == null || reason.isBlank()) {
        throw new IllegalArgumentException("reason is required");
      }

      details = Map.copyOf(
          Objects.requireNonNull(details, "details is required"));
    }

    @Override
    public Status status() {
      return Status.UNRESOLVED;
    }
  }

  public RecoveryPublicationDiscoveryItem {
    Objects.requireNonNull(jobId, "jobId is required");
    Objects.requireNonNull(day, "day is required");
    Objects.requireNonNull(candidate, "candidate is required");
    Objects.requireNonNull(outcome, "outcome is required");

    if (candidate.flowId() <= 0) {
      throw new IllegalArgumentException("flowId must be positive");
    }

    if (outcome instanceof Publications group
        && group.publications().stream().anyMatch(p -> !candidate.equals(p.source().candidate()))) {
      throw new IllegalArgumentException("Publication group belongs to another candidate");
    }

    if (outcome instanceof Compared compared
        && !candidate.equals(compared.source().candidate())) {

      throw new IllegalArgumentException(
          "Selected source belongs to a different candidate");
    }
  }

  public java.util.List<RecoveryPublicationDiscoveryItem> publicationItems() {
    if (!(outcome instanceof Publications group)) return java.util.List.of(this);
    return group.publications().stream()
        .map(p -> new RecoveryPublicationDiscoveryItem(jobId, day, candidate, p)).toList();
  }

  public String partitionKey() {
    return jobId + "_" + day;
  }

  public String rowKey() {
    return String.format(
        Locale.ROOT, "FLOW_%020d", candidate.flowId());
  }
}