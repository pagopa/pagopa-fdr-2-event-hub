package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryBlobSnapshot;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RecoveryPublicationSourceSelectorTest {

  private static final String JSON_SESSION =
      "a92570e7-d5f5-49da-bb8f-0226e2d95ac7";

  private static final String XML_SESSION =
      "6ecc100f-cd56-422d-815b-8243edc81a84";

  private final RecoveryPublicationSourceSelector selector =
      new RecoveryPublicationSourceSelector(
          new RecoveryPublicationSourceMapper(
              new RecoveryFdr1DateNormalizer()));

  private final RecoveryFlowCandidate candidate =
      new RecoveryFlowCandidate(
          593L,
          "flow-1",
          2L,
          "psp-1",
          "org-1",
          LocalDateTime.parse("2026-10-29T16:39:37"));

  @Test
  void shouldSelectEveryCompatibleXmlSessionWhenJsonIsMissing() {
    var first = xml(true).source();
    var second = new RecoveryFdr1SourceVerifier.Inspected(first.source(),
        new RecoveryFdr1BlobMetadataInspector.Valid(JSON_SESSION, true));
    var xml = new RecoveryFdr1SourceResolver.Unresolved(
        RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH, List.of(first, second));
    var evidence = evidence(new RecoveryFdr3SourceVerifier.BlobMissing(candidate), xml);
    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class,
        selector.select(evidence));
    assertEquals(2, selected.sources().size());
    assertEquals(Set.of(JSON_SESSION, XML_SESSION), selected.sources().stream()
        .map(RecoveryPublicationSource::sessionId).collect(java.util.stream.Collectors.toSet()));
    org.junit.jupiter.api.Assertions.assertTrue(selected.sources().stream()
        .allMatch(RecoveryPublicationSource::sessionScoped));
  }

  @Test
  void shouldRejectRepeatedSessionWithoutContentFingerprint() {
    var first = xml(true).source();
    var xml = new RecoveryFdr1SourceResolver.Unresolved(
        RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH, List.of(first, first));
    assertUnresolved(selector.select(evidence(new RecoveryFdr3SourceVerifier.BlobMissing(candidate), xml)),
        RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_SESSION);
  }

  @ParameterizedTest
  @CsvSource({
      "true,false,FDR3_JSON",
      "false,true,FDR1_XML"
  })
  void shouldSelectAccordingToVerifiedOriginEvidence(
      boolean jsonElaborate,
      boolean xmlElaborate,
      RecoveryPublicationSource.SourceType expectedType) {

    var evidence =
        evidence(json(jsonElaborate), xml(xmlElaborate));

    var result = selector.select(evidence);

    var source = result instanceof RecoveryPublicationSourceSelector.Selected selected
        ? selected.source()
        : assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class, result)
            .sources().get(0);

    assertEquals(expectedType, source.sourceType());

    String expectedSession =
        expectedType == RecoveryPublicationSource.SourceType.FDR3_JSON
            ? JSON_SESSION : XML_SESSION;

    assertEquals(expectedSession, source.sessionId());
  }

  @Test
  void shouldRejectConflictingOrigins() {
    var evidence = evidence(json(true), xml(true));
    assertUnresolved(selector.select(evidence),
        RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_ORIGINS);
  }

  @Test
  void shouldRejectUndeterminedOrigin() {
    var evidence = evidence(json(false), xml(false));
    assertUnresolved(selector.select(evidence),
        RecoveryPublicationSourceSelector.UnresolvedReason.ORIGIN_UNDETERMINED);
  }

  @Test
  void shouldSelectXmlWhenJsonIsMissing() {
    var evidence =
        evidence(
            new RecoveryFdr3SourceVerifier.BlobMissing(candidate),
            xml(true));

    var selected =
        assertInstanceOf(
            RecoveryPublicationSourceSelector.SelectedPublications.class,
            selector.select(evidence));

    assertEquals(1, selected.sources().size());
    assertEquals(RecoveryPublicationSource.SourceType.FDR1_XML, selected.sources().get(0).sourceType());
    assertEquals(XML_SESSION, selected.sources().get(0).sessionId());
  }

  @Test
  void shouldSelectJsonWhenXmlHasNoCandidates() {
    var evidence =
        evidence(
            json(true),
            unresolvedXml(
                RecoveryFdr1SourceResolver.UnresolvedReason
                    .NO_CANDIDATES));

    var selected =
        assertInstanceOf(
            RecoveryPublicationSourceSelector.Selected.class,
            selector.select(evidence));

    assertEquals(
        RecoveryPublicationSource.SourceType.FDR3_JSON,
        selected.source().sourceType());
  }

  @Test
  void shouldPreferJsonOverAmbiguousXml() {
    var evidence =
        evidence(
            json(true),
            unresolvedXml(
                RecoveryFdr1SourceResolver.UnresolvedReason
                    .AMBIGUOUS_MATCH));

    assertInstanceOf(RecoveryPublicationSourceSelector.Selected.class, selector.select(evidence));
  }

  @Test
  void shouldKeepMissingSourcesUnresolved() {
    var evidence =
        evidence(
            new RecoveryFdr3SourceVerifier.BlobMissing(candidate),
            unresolvedXml(
                RecoveryFdr1SourceResolver.UnresolvedReason
                    .NO_CANDIDATES));

    assertUnresolved(
        selector.select(evidence),
        RecoveryPublicationSourceSelector.UnresolvedReason
            .ORIGIN_UNDETERMINED);
  }

  @Test
  void shouldBlockInvalidJsonMetadataEvenWhenXmlIsEligible() {
    var issue =
            new RecoveryFdr3BlobMetadataInspector.Unresolved(RecoveryFdr3BlobMetadataInspector.Reason.MISSING_METADATA,
                    "sessionId");

    var evidence =
        evidence(
            new RecoveryFdr3SourceVerifier.MetadataUnresolved(
                candidate, blob("fdr3-flows"), issue),
            xml(true));

    assertUnresolved(
        selector.select(evidence),
        RecoveryPublicationSourceSelector.UnresolvedReason
            .JSON_UNRESOLVED);
  }

  @Test
  void shouldRejectNull() {
    assertThrows(
        NullPointerException.class,
        () -> selector.select(null));
  }

  @Test
  void shouldBlockXmlCandidateLimit() {
    var xml =
        new RecoveryFdr1SourceResolver.Unresolved(
            RecoveryFdr1SourceResolver.UnresolvedReason
                .CANDIDATE_LIMIT_EXCEEDED,
            List.of(),
            Map.of(
                "candidateLimit", "20",
                "observedCandidatesAtLeast", "21"));

    var inspection = evidence(json(true), xml);

    assertUnresolved(selector.select(inspection),
        RecoveryPublicationSourceSelector.UnresolvedReason.XML_UNRESOLVED);
  }

  @ParameterizedTest
  @CsvSource({"true", "false"})
  void shouldRejectConvertedOnlyXmlWhenJsonIsNotOriginal(boolean jsonMissing) {
    var json = jsonMissing ? new RecoveryFdr3SourceVerifier.BlobMissing(candidate) : json(false);
    assertUnresolved(selector.select(evidence(json, xml(false))),
        RecoveryPublicationSourceSelector.UnresolvedReason.ORIGIN_UNDETERMINED);
  }

  @Test
  void shouldKeepAllOriginalXmlSessionsAndExcludeConvertedCopies() {
    var first = xml(true).source();
    var second = new RecoveryFdr1SourceVerifier.Inspected(first.source(),
        new RecoveryFdr1BlobMetadataInspector.Valid(JSON_SESSION, true));
    var converted = xml(false).source();
    var xml = new RecoveryFdr1SourceResolver.Unresolved(
        RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH,
        List.of(first, converted, second));
    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class,
        selector.select(evidence(json(false), xml)));
    assertEquals(Set.of(JSON_SESSION, XML_SESSION), selected.sources().stream()
        .map(RecoveryPublicationSource::sessionId).collect(java.util.stream.Collectors.toSet()));
    assertEquals(2, selected.sources().size());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void shouldSelectOneIdenticalCopyIndependentlyOfListingOrder(boolean reverseOrder) {
    var first = xmlCopy("a.xml.zip", XML_SESSION, "a".repeat(64));
    var second = xmlCopy("z.xml.zip", XML_SESSION, "a".repeat(64));
    var matches = reverseOrder ? List.of(second, first) : List.of(first, second);
    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class,
        selectCopies(matches));

    assertEquals(1, selected.sources().size());
    assertEquals(XML_SESSION, selected.sources().get(0).sessionId());
    assertEquals("a.xml.zip", selected.sources().get(0).blob().blobName());
  }

  @Test
  void shouldRejectDifferentContentForTheSameSession() {
    assertUnresolved(selectCopies(List.of(
        xmlCopy("a.xml.zip", XML_SESSION, "a".repeat(64)),
        xmlCopy("b.xml.zip", XML_SESSION, "b".repeat(64)))),
        RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_SESSION);
  }

  @Test
  void shouldCheckAllCopiesBeforeSelectingASession() {
    assertUnresolved(selectCopies(List.of(
        xmlCopy("a.xml.zip", XML_SESSION, "a".repeat(64)),
        xmlCopy("b.xml.zip", XML_SESSION, "a".repeat(64)),
        xmlCopy("c.xml.zip", XML_SESSION, "b".repeat(64)))),
        RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_SESSION);
  }

  @Test
  void shouldRejectDuplicateWhenOneFingerprintIsMissing() {
    assertUnresolved(selectCopies(List.of(
        xmlCopy("a.xml.zip", XML_SESSION, "a".repeat(64)),
        xmlCopy("b.xml.zip", XML_SESSION, null))),
        RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_SESSION);
  }

  @Test
  void shouldKeepDistinctSessionsEvenWhenContentIsIdentical() {
    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class,
        selectCopies(List.of(
            xmlCopy("a.xml.zip", XML_SESSION, "a".repeat(64)),
            xmlCopy("b.xml.zip", JSON_SESSION, "a".repeat(64)))));
    assertEquals(2, selected.sources().size());
    assertEquals(Set.of(XML_SESSION, JSON_SESSION), selected.sources().stream()
        .map(RecoveryPublicationSource::sessionId).collect(java.util.stream.Collectors.toSet()));
  }

  private RecoveryPublicationSourceSelector.Selection selectCopies(
      List<RecoveryFdr1SourceVerifier.Inspected> matches) {
    var xml = new RecoveryFdr1SourceResolver.Unresolved(
        RecoveryFdr1SourceResolver.UnresolvedReason.AMBIGUOUS_MATCH, new java.util.ArrayList<>(matches));
    return selector.select(evidence(new RecoveryFdr3SourceVerifier.BlobMissing(candidate), xml));
  }

  private RecoveryFdr1SourceVerifier.Inspected xmlCopy(
      String blobName, String sessionId, String fingerprint) {
    var original = xml(true).source().source();
    var snapshot = new RecoveryBlobSnapshot("fdr1-flows", blobName, "etag-copy", 100L, Map.of());
    var inspected = new RecoveryFdr1SourceInspector.Inspection(candidate, snapshot,
        original.envelope(), original.report(), original.comparison(), fingerprint);
    return new RecoveryFdr1SourceVerifier.Inspected(inspected,
        new RecoveryFdr1BlobMetadataInspector.Valid(sessionId, true));
  }

  private RecoveryPublicationSourceInspector.Inspection evidence(
      RecoveryFdr3SourceVerifier.Result json,
      RecoveryFdr1SourceResolver.Resolution xml) {

    return new RecoveryPublicationSourceInspector.Inspection(
        candidate, json, xml);
  }

  private RecoveryFdr3SourceVerifier.Verified json(
      boolean elaborate) {

    return new RecoveryFdr3SourceVerifier.Verified(
        candidate,
        blob("fdr3-flows"),
        new RecoveryFdr3BlobMetadataInspector.Valid(
            JSON_SESSION, elaborate),
        new RecoveryFdr3IdentityReader.Identity(
            candidate.name(),
            candidate.revision(),
            candidate.pspDomainId(),
            candidate.orgDomainId(),
            Instant.parse("2026-10-29T16:39:37Z")));
  }

  private RecoveryFdr1SourceResolver.Resolved xml(
      boolean elaborate) {

    var inspection =
        new RecoveryFdr1SourceInspector.Inspection(
            candidate,
            blob("fdr1-flows"),
            new RecoveryFdr1EnvelopeReader.RequestIdentity(
                candidate.name(),
                candidate.pspDomainId(),
                candidate.orgDomainId(),
                "2026-10-29T16:39:37Z"),
            new RecoveryFdr1ReportReader.ReportIdentity(
                candidate.name(),
                "2026-10-29T16:39:37Z",
                "A",
                "inner-sender",
                "G",
                "inner-receiver",
                1L,
                1L),
            new RecoveryFdr1IdentityMatcher.Comparison(Set.of()));

    return new RecoveryFdr1SourceResolver.Resolved(
        new RecoveryFdr1SourceVerifier.Inspected(
            inspection,
            new RecoveryFdr1BlobMetadataInspector.Valid(
                XML_SESSION, elaborate)));
  }

  private static RecoveryFdr1SourceResolver.Unresolved unresolvedXml(
      RecoveryFdr1SourceResolver.UnresolvedReason reason) {

    return new RecoveryFdr1SourceResolver.Unresolved(
        reason, List.of());
  }

  private static RecoveryBlobSnapshot blob(String container) {
    return new RecoveryBlobSnapshot(
        container,
        "original-blob",
        "\"etag-1\"",
        100L,
        Map.of());
  }

  private static void assertUnresolved(
      RecoveryPublicationSourceSelector.Selection result,
      RecoveryPublicationSourceSelector.UnresolvedReason reason) {

    var unresolved =
        assertInstanceOf(
            RecoveryPublicationSourceSelector.Unresolved.class,
            result);

    assertEquals(reason, unresolved.reason());
  }
}