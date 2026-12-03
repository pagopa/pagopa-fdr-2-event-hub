package it.gov.pagopa.fdr.to.eventhub.model.recovery;

import static org.junit.jupiter.api.Assertions.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationExecutionTableMapper;

class RecoveryPublicationSessionsTest {
  private RecoveryPublicationSource source(long flowId, long revision, String session) {
    var candidate = new RecoveryFlowCandidate(flowId, "flow", revision, "psp", "org",
        LocalDateTime.parse("2026-10-02T00:30:32.095"));
    return new RecoveryPublicationSource(candidate,
        new RecoveryBlobSnapshot("fdr1-flows", "flow.xml.zip", "etag", 100, Map.of()),
        RecoveryPublicationSource.SourceType.FDR1_XML, session,
        Instant.parse("2026-10-02T00:30:32.095960Z"), true);
  }

  @Test void shouldSharePublicationIdentityAcrossJsonAndXmlSources() {
    var xml = source(1, 1, "0a53fb05-e142-484e-b1b8-5bb1f0d001f1");
    var json = new RecoveryPublicationSource(xml.candidate(),
        new RecoveryBlobSnapshot("fdr3-flows", "flow_1.json.zip", "json-etag", 100, Map.of()),
        RecoveryPublicationSource.SourceType.FDR3_JSON, xml.sessionId(),
        Instant.parse("2026-10-02T00:30:32.095Z"), true);
    assertEquals(xml.executionRowKey(), json.executionRowKey());
    assertTrue(xml.samePublicationAs(json));
  }

  @Test void shouldShareExecutionIdentityAcrossPostgresRevisionsButNotSessions() {
    var first = source(1, 1, "0a53fb05-e142-484e-b1b8-5bb1f0d001f1");
    var alias = source(2, 2, first.sessionId());
    var other = source(2, 2, "23d7b2a2-bfff-48c3-8f1a-66e6c1813cc6");
    assertEquals(first.executionRowKey(), alias.executionRowKey());
    assertTrue(first.samePublicationAs(alias));
    assertNotEquals(first.executionRowKey(), other.executionRowKey());
    assertFalse(first.samePublicationAs(other));
  }

  @Test void shouldReadOldSourceJsonWithoutSessionScopedAndKeepItsExecutionKey() {
    var xml = source(1, 1, "0a53fb05-e142-484e-b1b8-5bb1f0d001f1");
    var legacy = new RecoveryPublicationSource(xml.candidate(), xml.blob(), xml.sourceType(),
        xml.sessionId(), xml.eventFlowDate());
    var execution = new RecoveryPublicationExecution(UUID.randomUUID(), LocalDate.of(2026, 10, 1),
        legacy, RecoveryPublicationExecution.Status.PENDING, null, null, Instant.EPOCH, Instant.EPOCH);
    var mapper = new RecoveryPublicationExecutionTableMapper();
    var entity = mapper.toEntity(execution);
    entity.addProperty("SourceJson", ((String) entity.getProperties().get("SourceJson"))
        .replace(",\"sessionScoped\":false", ""));
    assertEquals(execution, mapper.toExecution(entity));
    assertEquals("EXECUTION_FLOW_00000000000000000001", execution.rowKey());
  }
}
