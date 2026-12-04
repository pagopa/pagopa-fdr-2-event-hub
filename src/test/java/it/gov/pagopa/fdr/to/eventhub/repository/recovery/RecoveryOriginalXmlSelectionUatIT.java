package it.gov.pagopa.fdr.to.eventhub.repository.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryBlobDecompressor;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1BlobMetadataInspector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1DateNormalizer;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1EnvelopeReader;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1IdentityMatcher;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1PaymentEventReader;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1PayloadDecoder;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1ReportReader;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1SourceInspector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1SourceResolver;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr1SourceVerifier;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr3BlobMetadataInspector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr3IdentityMatcher;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr3IdentityReader;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr3SourceInspector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryFdr3SourceVerifier;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryPaymentEventSelector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryPublicationSourceInspector;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryPublicationSourceMapper;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.RecoveryPublicationSourceSelector;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Read-only UAT source verification. No PostgreSQL, Table Storage or Event Hub access. */
@EnabledIfEnvironmentVariable(named = "RECOVERY_ORIGINAL_XML_UAT_TESTS", matches = "true")
class RecoveryOriginalXmlSelectionUatIT {

  private static final String FLOW = "2026-11-11CIPBITMM-POSN000004";
  private static final LocalDate PAYMENT_DAY = LocalDate.of(2026, 11, 4);
  private static final int MAX_BYTES = 8 * 1024 * 1024;

  @ParameterizedTest
  @CsvSource({
      "157643,2,2026-11-12T08:58:43,ae4da740-8df7-4bcb-80ab-bdec4f2382e7",
      "157644,3,2026-11-12T09:05:21,b0f23d62-d51f-4506-87c7-2acad61c2df7"
  })
  void shouldSelectOriginalXmlInsteadOfConvertedJson(
      long flowId, long revision, String flowDate, String expectedSession) throws Exception {
    var connectionString = System.getenv("RECOVERY_UAT_STORAGE_CONNECTION_STRING");
    assertNotNull(connectionString, "RECOVERY_UAT_STORAGE_CONNECTION_STRING is required");
    assertFalse(connectionString.isBlank());
    var service = new BlobServiceClientBuilder().connectionString(connectionString).buildClient();
    assertEquals("pagopauweufdrsa", service.getAccountName(), "Only UAT is allowed");

    var candidate = new RecoveryFlowCandidate(flowId, FLOW, revision, "CIPBITMM", "77777777777",
        LocalDateTime.parse(flowDate));
    var content = new RecoveryBlobContentRepository(
        service.getBlobContainerClient("fdr1-flows"), "fdr1-flows", MAX_BYTES);
    var decompressor = new RecoveryBlobDecompressor(MAX_BYTES);
    var decoder = new RecoveryFdr1PayloadDecoder(MAX_BYTES);
    var inspector = inspector(service, content, decompressor, decoder);
    var evidence = inspector.inspect(candidate);
    var json = assertInstanceOf(RecoveryFdr3SourceVerifier.Verified.class, evidence.fdr3());
    assertFalse(json.metadata().elaborate(), "This fixture requires a converted FDR3 JSON");

    var selector = new RecoveryPublicationSourceSelector(
        new RecoveryPublicationSourceMapper(new RecoveryFdr1DateNormalizer()));
    var selected = assertInstanceOf(RecoveryPublicationSourceSelector.SelectedPublications.class,
        selector.select(evidence));
    assertEquals(1, selected.sources().size(), "One XML matches this revision's flow date");
    var source = selected.sources().get(0);
    assertEquals(RecoveryPublicationSource.SourceType.FDR1_XML, source.sourceType());
    assertEquals(expectedSession, source.sessionId());
    assertEquals("true", source.blob().metadata().get("elaborate"));

    var reader = new RecoveryFdr1PaymentEventReader(
        content, decompressor, decoder, new RecoveryPaymentEventSelector());
    try (var events = reader.read(PAYMENT_DAY, source)) {
      var payments = events.toList();
      assertEquals(1, payments.size());
      var payment = payments.get(0);
      assertEquals(expectedSession, payment.getUniqueId());
      assertEquals(FLOW, payment.getFlowId());
      assertEquals("CIPBITMM", payment.getPsp());
      assertEquals("77777777777", payment.getDomainId());
      assertEquals(PAYMENT_DAY.atStartOfDay(), payment.getSinglePaymentOutcomeDate());
      assertEquals(0, new BigDecimal("100.00").compareTo(payment.getAmount()));
    }
    System.out.printf(
        "UAT origin verified: flowId=%d, revision=%d, source=FDR1_XML, sessionId=%s, "
            + "paymentDay=%s, payments=1, postgres=none, writes=none, sends=none%n",
        flowId, revision, expectedSession, PAYMENT_DAY);
  }

  private static RecoveryPublicationSourceInspector inspector(BlobServiceClient service,
      RecoveryBlobContentRepository content, RecoveryBlobDecompressor decompressor,
      RecoveryFdr1PayloadDecoder decoder) {
    var jsonContainer = service.getBlobContainerClient("fdr3-flows");
    var jsonVerifier = new RecoveryFdr3SourceVerifier(
        new RecoveryFdr3SourceInspector(new RecoveryFdr3BlobRepository(jsonContainer),
            new RecoveryFdr3BlobMetadataInspector()),
        new RecoveryFdr3BlobContentRepository(jsonContainer, MAX_BYTES), decompressor,
        new RecoveryFdr3IdentityReader(), new RecoveryFdr3IdentityMatcher());
    var xmlInspector = new RecoveryFdr1SourceInspector(content, decompressor,
        new RecoveryFdr1EnvelopeReader(), decoder, new RecoveryFdr1ReportReader(),
        new RecoveryFdr1IdentityMatcher(new RecoveryFdr1DateNormalizer()));
    var xmlResolver = new RecoveryFdr1SourceResolver(
        new RecoveryFdr1BlobRepository(service.getBlobContainerClient("fdr1-flows"), 20),
        new RecoveryFdr1SourceVerifier(new RecoveryFdr1BlobMetadataInspector(), xmlInspector));
    return new RecoveryPublicationSourceInspector(jsonVerifier, xmlResolver);
  }
}
