package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryAdxPublicationPresence;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryBlobSnapshot;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryItem;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryBlobContentRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryFdr1BlobRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryItemTableMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Uses a downloaded UAT XML; changes only in-memory copies. No network or sends. */
@EnabledIfEnvironmentVariable(named = "RECOVERY_XML_COPIES_FIXTURE_TESTS", matches = "true")
class RecoveryXmlCopiesFixtureIT {

  private static final String FLOW = "2026-11-11CIPBITMM-POSN000004";
  private static final String SESSION = "ae4da740-8df7-4bcb-80ab-bdec4f2382e7";
  private static final String OTHER_SESSION = "11111111-2222-4333-8444-555555555555";
  private static final LocalDate DAY = LocalDate.of(2026, 11, 4);
  private static final int LIMIT = 8 * 1024 * 1024;
  private static final RecoveryFlowCandidate CANDIDATE = new RecoveryFlowCandidate(
      157643L, FLOW, 2L, "CIPBITMM", "77777777777",
      LocalDateTime.parse("2026-11-12T08:58:43"));

  enum Scenario {
    IDENTICAL, REVERSED_ORDER, DIFFERENT_GZIP_HEADER, DIFFERENT_XML,
    THREE_COPIES_WITH_CONFLICT, DISTINCT_SESSION, DISTINCT_SESSION_DIFFERENT_XML,
    SESSION_CASE, CONVERTED_COPY, DIFFERENT_DATE, INVALID_METADATA
  }

  @ParameterizedTest
  @EnumSource(Scenario.class)
  void shouldVerifyCopiesWithRealXmlAndApplicationComponents(Scenario scenario) throws Exception {
    String directory = System.getenv("RECOVERY_XML_COPIES_FIXTURE_DIR");
    assertNotNull(directory, "RECOVERY_XML_COPIES_FIXTURE_DIR is required");
    byte[] original = Files.readAllBytes(Path.of(directory, "pidm2657-original-xml-a.zip"));
    var decompressor = new RecoveryBlobDecompressor(LIMIT);
    byte[] xml = decompressor.decompress(original);
    var decoder = new RecoveryFdr1PayloadDecoder(LIMIT);
    var content = mock(RecoveryBlobContentRepository.class);
    var blobs = mock(RecoveryFdr1BlobRepository.class);
    var first = snapshot("a", SESSION, true, original);
    var originals = new ArrayList<RecoveryBlobSnapshot>();
    originals.add(first);
    when(content.download(first)).thenReturn(original);
    configureCopies(scenario, original, xml, originals, content);
    when(blobs.listCandidates(CANDIDATE)).thenReturn(originals);

    var xmlInspector = new RecoveryFdr1SourceInspector(content, decompressor,
        new RecoveryFdr1EnvelopeReader(), decoder, new RecoveryFdr1ReportReader(),
        new RecoveryFdr1IdentityMatcher(new RecoveryFdr1DateNormalizer()));
    var resolver = new RecoveryFdr1SourceResolver(blobs,
        new RecoveryFdr1SourceVerifier(new RecoveryFdr1BlobMetadataInspector(), xmlInspector));
    var jsonVerifier = mock(RecoveryFdr3SourceVerifier.class);
    when(jsonVerifier.verify(CANDIDATE)).thenReturn(new RecoveryFdr3SourceVerifier.BlobMissing(CANDIDATE));
    var evidence = new RecoveryPublicationSourceInspector(jsonVerifier, resolver).inspect(CANDIDATE);
    var selection = new RecoveryPublicationSourceSelector(
        new RecoveryPublicationSourceMapper(new RecoveryFdr1DateNormalizer())).select(evidence);
    var reason = expectedFailure(scenario);
    if (reason != null) {
      var unresolved = assertInstanceOf(RecoveryPublicationSourceSelector.Unresolved.class, selection);
      assertEquals(reason, unresolved.reason());
      System.out.printf("XML matrix: scenario=%s, result=%s, network=none, sends=none%n", scenario, reason);
      return;
    }

    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class, selection);
    int expected = scenario == Scenario.DISTINCT_SESSION
        || scenario == Scenario.DISTINCT_SESSION_DIFFERENT_XML ? 2 : 1;
    assertEquals(expected, selected.sources().size());
    assertEquals(first.blobName(), selected.sources().stream()
        .filter(source -> SESSION.equalsIgnoreCase(source.sessionId()))
        .findFirst().orElseThrow().blob().blobName());
    var reader = new RecoveryFdr1PaymentEventReader(content, decompressor, decoder,
        new RecoveryPaymentEventSelector());
    for (var source : selected.sources()) {
      try (var events = reader.read(DAY, source)) {
        var payments = events.toList();
        assertEquals(1, payments.size());
        assertEquals(source.sessionId(), payments.get(0).getUniqueId());
        assertEquals(DAY.atStartOfDay(), payments.get(0).getSinglePaymentOutcomeDate());
      }
    }
    verifyPersistenceAndPresence(selected);
    System.out.printf("XML matrix: scenario=%s, publications=%d, roundTrip=OK, "
        + "presence=OK, paymentsPerSession=1, network=none, sends=none%n", scenario, expected);
  }

  private static RecoveryPublicationSourceSelector.UnresolvedReason expectedFailure(Scenario scenario) {
    return switch (scenario) {
      case DIFFERENT_XML, THREE_COPIES_WITH_CONFLICT ->
          RecoveryPublicationSourceSelector.UnresolvedReason.CONFLICTING_SESSION;
      case INVALID_METADATA -> RecoveryPublicationSourceSelector.UnresolvedReason.XML_UNRESOLVED;
      default -> null;
    };
  }

  private static void configureCopies(Scenario scenario, byte[] original, byte[] xml,
      List<RecoveryBlobSnapshot> blobs, RecoveryBlobContentRepository content) throws Exception {
    byte[] bytes = copyBytes(scenario, original, xml);
    String session = switch (scenario) {
      case DISTINCT_SESSION, DISTINCT_SESSION_DIFFERENT_XML -> OTHER_SESSION;
      case SESSION_CASE -> SESSION.toUpperCase(Locale.ROOT);
      case INVALID_METADATA -> "not-a-uuid";
      default -> SESSION;
    };
    var copy = snapshot("b", session, scenario != Scenario.CONVERTED_COPY, bytes);
    blobs.add(copy);
    when(content.download(copy)).thenReturn(bytes);
    if (scenario == Scenario.REVERSED_ORDER) java.util.Collections.reverse(blobs);
    if (scenario == Scenario.THREE_COPIES_WITH_CONFLICT) {
      byte[] different = gzip((new String(xml, StandardCharsets.UTF_8) + "\n")
          .getBytes(StandardCharsets.UTF_8));
      var third = snapshot("c", SESSION, true, different);
      blobs.add(third);
      when(content.download(third)).thenReturn(different);
    }
  }

  private static byte[] copyBytes(Scenario scenario, byte[] original, byte[] xml) throws Exception {
    return switch (scenario) {
      case DIFFERENT_GZIP_HEADER -> {
        byte[] bytes = gzip(xml);
        bytes[4] = (byte) (original[4] ^ 1);
        assertNotEquals(Arrays.toString(original), Arrays.toString(bytes));
        yield bytes;
      }
      case DIFFERENT_XML, DISTINCT_SESSION_DIFFERENT_XML, CONVERTED_COPY ->
          gzip((new String(xml, StandardCharsets.UTF_8) + "\n").getBytes(StandardCharsets.UTF_8));
      case DIFFERENT_DATE -> gzip(new String(xml, StandardCharsets.UTF_8)
          .replace("09:58:43", "09:58:44").getBytes(StandardCharsets.UTF_8));
      default -> original;
    };
  }

  private static RecoveryBlobSnapshot snapshot(String suffix, String session, boolean original, byte[] bytes) {
    return new RecoveryBlobSnapshot("fdr1-flows", FLOW + "_matrix_" + suffix + ".xml.zip",
        "memory-etag-" + suffix, bytes.length,
        Map.of("elaborate", Boolean.toString(original), "sessionId", session,
            "serviceIdentifier", "FDR001", "insertedTimestamp", "2026-11-12T09:58:44.840945"));
  }

  private static byte[] gzip(byte[] bytes) throws Exception {
    var output = new ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(output)) {
      gzip.write(bytes);
    }
    return output.toByteArray();
  }

  private static void verifyPersistenceAndPresence(RecoveryPublicationSourceSelector.SelectedPublications selected) {
    var values = selected.sources().stream().map(source -> new RecoveryPublicationDiscoveryItem.Compared(
        source, RecoveryPublicationDiscoveryItem.Status.ABSENT, 0)).toList();
    var item = new RecoveryPublicationDiscoveryItem(UUID.randomUUID(), DAY, CANDIDATE,
        new RecoveryPublicationDiscoveryItem.Publications(values));
    var mapper = new RecoveryPublicationDiscoveryItemTableMapper();
    assertEquals(item, mapper.toItem(mapper.toEntity(item)));
    var absent = new RecoveryPublicationPresenceIndex(DAY, List.of());
    var presences = new ArrayList<RecoveryAdxPublicationPresence>();
    for (var source : selected.sources()) {
      assertEquals(RecoveryPublicationPresenceIndex.Presence.ABSENT, absent.compare(source).presence());
      presences.add(new RecoveryAdxPublicationPresence(DAY, FLOW, CANDIDATE.pspDomainId(),
          CANDIDATE.orgDomainId(), UUID.fromString(source.sessionId()), 1));
    }
    var present = new RecoveryPublicationPresenceIndex(DAY, presences);
    for (var source : selected.sources()) {
      assertEquals(RecoveryPublicationPresenceIndex.Presence.PRESENT_UNVERIFIED,
          present.compare(source).presence());
    }
    var partial = new RecoveryPublicationPresenceIndex(DAY, List.of(presences.get(0)));
    assertEquals(1L, selected.sources().stream()
        .filter(source -> partial.compare(source).presence()
            == RecoveryPublicationPresenceIndex.Presence.PRESENT_UNVERIFIED).count());
  }
}
