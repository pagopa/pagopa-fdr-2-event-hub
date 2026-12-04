package it.gov.pagopa.fdr.to.eventhub.repository.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.rest.SimpleResponse;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.models.TableEntity;
import com.azure.data.tables.models.TableEntityUpdateMode;
import com.azure.data.tables.models.TableServiceError;
import com.azure.data.tables.models.TableServiceException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryExecutionCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryCheckpoint;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RecoveryExecutionCheckpointRepositoryTest {
  private final TableClient table = mock(TableClient.class);
  private final RecoveryExecutionCheckpointRepository repository =
      new RecoveryExecutionCheckpointRepository(table);
  private final RecoveryPublicationDiscoveryCheckpoint discovery =
      new RecoveryPublicationDiscoveryCheckpoint(
          UUID.randomUUID(),
          LocalDate.of(2026, 10, 2),
          3,
          3,
          2,
          1,
          0,
          1,
          RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED);

  @Test
  void shouldRoundTripResumeStateAndUpdateWithSpecificEtag() {
    var entity = new AtomicReference<TableEntity>();
    doAnswer(
            call -> {
              TableEntity value = call.getArgument(0);
              value.addProperty("odata.etag", "etag-1");
              entity.set(value);
              return null;
            })
        .when(table)
        .createEntityWithResponse(any(), any(), any());
    when(table.getEntityWithResponse(
            eq(discovery.partitionKey()),
            eq(RecoveryExecutionCheckpointRepository.ROW_KEY),
            isNull(),
            any(),
            any()))
        .thenAnswer(call -> new SimpleResponse<>(null, 200, new HttpHeaders(), entity.get()));
    var initial = new RecoveryExecutionCheckpoint(discovery, 1, 1, 0, 0, 1, 1, 0, 0, 1);
    var stored = repository.save(initial, null);
    assertEquals(initial, stored.checkpoint());
    assertEquals("etag-1", stored.etag());
    doAnswer(
            call -> {
              TableEntity value = call.getArgument(0);
              assertEquals("etag-1", value.getETag());
              value.addProperty("odata.etag", "etag-2");
              entity.set(value);
              return null;
            })
        .when(table)
        .updateEntityWithResponse(any(), eq(TableEntityUpdateMode.REPLACE), eq(true), any(), any());
    var advanced = new RecoveryExecutionCheckpoint(discovery, 2, 1, 1, 0, 2, 1, 1, 0, 2);
    assertEquals(advanced, repository.save(advanced, stored.etag()).checkpoint());
    assertEquals(2L, entity.get().getProperty("LastFlowId"));
    var differentDiscovery = discovery.withTotalCandidateCount(999L);
    assertThrows(IllegalStateException.class, () -> repository.find(differentDiscovery));
    entity.get().addProperty("ProgressJson", "{}");
    assertThrows(IllegalStateException.class, () -> repository.find(discovery));
  }

  @Test
  void shouldDistinguishMissingCheckpointFromStorageFailure() {
    var missing = error(404, "ResourceNotFound");
    var missingTable = error(404, "TableNotFound");
    when(table.getEntityWithResponse(any(), any(), isNull(), any(), any()))
        .thenThrow(missing, missingTable);
    assertTrue(repository.find(discovery).isEmpty());
    assertThrows(TableServiceException.class, () -> repository.find(discovery));
  }

  @Test
  void shouldRejectInvalidCountersAndWildcardConcurrency() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new RecoveryExecutionCheckpoint(discovery, 2, 0, 1, 0, 2, 1, 1, 0, 2));
    var valid = new RecoveryExecutionCheckpoint(discovery, 1, 1, 0, 0, 1, 1, 0, 0, 1);
    assertThrows(
        IllegalArgumentException.class,
        () -> new RecoveryExecutionCheckpointRepository.Stored(valid, "*"));
  }

  private static TableServiceException error(int status, String code) {
    var response = mock(HttpResponse.class);
    when(response.getStatusCode()).thenReturn(status);
    return new TableServiceException(
        "storage error", response, new TableServiceError(code, "storage error"));
  }
}
