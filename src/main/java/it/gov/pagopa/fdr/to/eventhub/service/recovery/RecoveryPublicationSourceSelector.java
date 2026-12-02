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

    var json = inspection.fdr3() instanceof RecoveryFdr3SourceVerifier.Verified verified
        ? verified : null;
    if (json == null && !(inspection.fdr3() instanceof RecoveryFdr3SourceVerifier.BlobMissing)) {
      return new Unresolved(UnresolvedReason.JSON_UNRESOLVED, inspection);
    }
    if (hasBlockingXmlEvidence(inspection.fdr1())) {
      return new Unresolved(UnresolvedReason.XML_UNRESOLVED, inspection);
    }

    var originals = xmlMatches(inspection.fdr1()).stream()
        .filter(match -> match.metadata().elaborate()).toList();
    boolean jsonOriginal = json != null && json.metadata().elaborate();
    if (jsonOriginal && !originals.isEmpty()) {
      return new Unresolved(UnresolvedReason.CONFLICTING_ORIGINS, inspection);
    }
    if (jsonOriginal) {
      return new Selected(mapper.map(json).scopedToSession(), inspection);
    }
    if (originals.isEmpty()) {
      return new Unresolved(UnresolvedReason.ORIGIN_UNDETERMINED, inspection);
    }
    return selectXmlPublications(originals, inspection);
  }

  private static boolean hasBlockingXmlEvidence(RecoveryFdr1SourceResolver.Resolution resolution) {
    if (resolution instanceof RecoveryFdr1SourceResolver.NotRequired) return true;
    if (!(resolution instanceof RecoveryFdr1SourceResolver.Unresolved unresolved)) return false;
    return switch (unresolved.reason()) {
      case NO_CANDIDATES, NO_MATCH, AMBIGUOUS_MATCH -> false;
      default -> true;
    };
  }

  private static java.util.List<RecoveryFdr1SourceVerifier.Inspected> xmlMatches(
      RecoveryFdr1SourceResolver.Resolution resolution) {
    if (resolution instanceof RecoveryFdr1SourceResolver.Resolved xml) {
      return java.util.List.of(xml.source());
    }
    if (resolution instanceof RecoveryFdr1SourceResolver.Unresolved xml
        && xml.reason() == RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH) {
      return xml.inspections().stream()
          .filter(RecoveryFdr1SourceVerifier.Inspected.class::isInstance)
          .map(RecoveryFdr1SourceVerifier.Inspected.class::cast)
          .filter(match -> match.source().comparison().matches()).toList();
    }
    return java.util.List.of();
  }

  private Selection selectXmlPublications(
      java.util.List<RecoveryFdr1SourceVerifier.Inspected> matches,
      RecoveryPublicationSourceInspector.Inspection inspection) {
    var bySession = new java.util.LinkedHashMap<java.util.UUID,
        RecoveryFdr1SourceVerifier.Inspected>();
    var ordered = matches.stream().sorted(java.util.Comparator
        .comparing((RecoveryFdr1SourceVerifier.Inspected match) -> match.source().blob().blobName())
        .thenComparing(match -> match.source().blob().etag())).toList();
    for (var match : ordered) {
      var session = java.util.UUID.fromString(match.metadata().sessionId());
      var previous = bySession.putIfAbsent(session, match);
      if (previous != null && !sameXmlContent(previous, match)) {
        return new Unresolved(UnresolvedReason.CONFLICTING_SESSION, inspection);
      }
    }
    var sources = bySession.values().stream()
        .map(match -> mapper.map(new RecoveryFdr1SourceResolver.Resolved(match)).scopedToSession())
        .sorted(java.util.Comparator.comparing(RecoveryPublicationSource::sessionId)).toList();
    return new SelectedPublications(sources, inspection);
  }

  private static boolean sameXmlContent(RecoveryFdr1SourceVerifier.Inspected first,
      RecoveryFdr1SourceVerifier.Inspected second) {
    String fingerprint = first.source().decompressedXmlSha256();
    return fingerprint != null && !fingerprint.isBlank()
        && fingerprint.equals(second.source().decompressedXmlSha256());
  }
}
