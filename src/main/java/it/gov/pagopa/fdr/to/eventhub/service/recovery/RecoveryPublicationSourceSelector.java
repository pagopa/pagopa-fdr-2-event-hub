package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import java.util.Objects;

public final class RecoveryPublicationSourceSelector {

  public enum UnresolvedReason {
    JSON_UNRESOLVED,
    XML_UNRESOLVED,
    CONFLICTING_ORIGINS,
    ORIGIN_UNDETERMINED,
    XML_NO_PAYMENTS_FOR_DAY,
    CONFLICTING_SESSION
  }

  public sealed interface Selection permits Selected, Unresolved, SelectedPublications {
  }

  public record Selected(
      RecoveryPublicationSource source,
      RecoveryPublicationSourceInspector.Inspection evidence)
      implements Selection {
  }

  public record SelectedPublications(
      java.util.List<RecoveryPublicationSource> sources,
      RecoveryPublicationSourceInspector.Inspection evidence) implements Selection {
    public SelectedPublications { sources = java.util.List.copyOf(sources); }
  }

  public record Unresolved(
      UnresolvedReason reason,
      RecoveryPublicationSourceInspector.Inspection evidence)
      implements Selection {
  }

  private final RecoveryPublicationSourceMapper mapper;

  public RecoveryPublicationSourceSelector(
      RecoveryPublicationSourceMapper mapper) {

    this.mapper = Objects.requireNonNull(mapper, "mapper is required");
  }

  public Selection select(
      RecoveryPublicationSourceInspector.Inspection inspection) {

    Objects.requireNonNull(inspection, "inspection is required");

    if (inspection.fdr3() instanceof RecoveryFdr3SourceVerifier.Verified json) {
      return new Selected(mapper.map(json).scopedToSession(), inspection);
    }
    if (!(inspection.fdr3() instanceof RecoveryFdr3SourceVerifier.BlobMissing)) {
      return new Unresolved(UnresolvedReason.JSON_UNRESOLVED, inspection);
    }

    java.util.List<RecoveryFdr1SourceVerifier.Inspected> matches;
    if (inspection.fdr1() instanceof RecoveryFdr1SourceResolver.Resolved xml) {
      matches = java.util.List.of(xml.source());
    } else if (inspection.fdr1() instanceof RecoveryFdr1SourceResolver.Unresolved xml
        && xml.reason() == RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH) {
      matches = xml.inspections().stream()
          .filter(RecoveryFdr1SourceVerifier.Inspected.class::isInstance)
          .map(RecoveryFdr1SourceVerifier.Inspected.class::cast)
          .filter(x -> x.source().comparison().matches()).toList();
    } else {
      return new Unresolved(UnresolvedReason.XML_UNRESOLVED, inspection);
    }
    var sessions = new java.util.HashSet<java.util.UUID>();
    var sources = new java.util.ArrayList<RecoveryPublicationSource>();
    for (var match : matches) {
      var source = mapper.map(new RecoveryFdr1SourceResolver.Resolved(match)).scopedToSession();
      if (!sessions.add(java.util.UUID.fromString(source.sessionId()))) {
        return new Unresolved(UnresolvedReason.CONFLICTING_SESSION, inspection);
      }
      sources.add(source);
    }
    if (sources.isEmpty()) return new Unresolved(UnresolvedReason.XML_UNRESOLVED, inspection);
    sources.sort(java.util.Comparator.comparing(RecoveryPublicationSource::sessionId));
    return new SelectedPublications(sources, inspection);
  }
}