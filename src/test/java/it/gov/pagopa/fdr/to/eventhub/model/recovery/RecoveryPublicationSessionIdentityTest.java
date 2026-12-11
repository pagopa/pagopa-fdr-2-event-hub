package it.gov.pagopa.fdr.to.eventhub.model.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecoveryPublicationSessionIdentityTest {
  @Test
  void shouldReuseSameXmlSessionAcrossPostgresPrecisionAliasesAfterRestart() {
    var first = candidate(1, 195751000);
    var second = candidate(2, 764055000);
    var blob = new RecoveryBlobSnapshot("fdr1-flows", "original.xml.zip", "etag", 100, Map.of());
    var original = source(first, blob);
    var alias = source(second, blob);
    assertEquals(original.executionRowKey(), alias.executionRowKey());
    assertTrue(original.samePublicationAs(alias));
    assertTrue(alias.samePublicationAs(original));
    var changed =
        new RecoveryBlobSnapshot("fdr1-flows", "original.xml.zip", "new-etag", 100, Map.of());
    assertFalse(original.samePublicationAs(source(second, changed)));
    var differentSecond = new RecoveryFlowCandidate(second.flowId(), second.name(), second.revision(),
        second.pspDomainId(), second.orgDomainId(), second.flowDate().plusSeconds(1));
    assertFalse(original.samePublicationAs(source(differentSecond, blob)));
  }

  private static RecoveryFlowCandidate candidate(long id, int nanos) {
    return new RecoveryFlowCandidate(
        id, "flow", id, "psp", "org", LocalDateTime.of(2026, 11, 19, 6, 33, 5, nanos));
  }

  private static RecoveryPublicationSource source(
      RecoveryFlowCandidate candidate, RecoveryBlobSnapshot blob) {
    return new RecoveryPublicationSource(
        candidate,
        blob,
        RecoveryPublicationSource.SourceType.FDR1_XML,
        "5f82f24a-9ca8-4e5f-b32b-6397a183d4d8",
        Instant.parse("2026-11-19T06:33:05Z"),
        true);
  }
}
