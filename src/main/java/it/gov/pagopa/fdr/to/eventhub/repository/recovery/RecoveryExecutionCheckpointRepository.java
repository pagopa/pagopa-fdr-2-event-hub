package it.gov.pagopa.fdr.to.eventhub.repository.recovery;

import com.azure.core.util.Context;
import com.azure.data.tables.TableClient;
import com.azure.data.tables.models.TableEntity;
import com.azure.data.tables.models.TableEntityUpdateMode;
import com.azure.data.tables.models.TableServiceException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryExecutionCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryCheckpoint;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Uses the existing items table; EXECUTION_DAY is outside the FLOW_ query range. */
public final class RecoveryExecutionCheckpointRepository {
  public static final String ROW_KEY = "EXECUTION_DAY";
  private static final String PAYLOAD = "ProgressJson";
  private static final String SCHEMA = "SchemaVersion";
  private static final String VERSION = "1";
  private static final Duration TIMEOUT = Duration.ofSeconds(30);
  private static final JsonMapper MAPPER =
      JsonMapper.builder()
          .addModule(new JavaTimeModule())
          .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
          .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final TableClient table;

  public record Stored(RecoveryExecutionCheckpoint checkpoint, String etag) {
    public Stored {
      Objects.requireNonNull(checkpoint);
      if (etag == null || etag.isBlank() || "*".equals(etag)) {
        throw new IllegalArgumentException("A concrete execution checkpoint ETag is required");
      }
    }
  }

  public RecoveryExecutionCheckpointRepository(TableClient table) {
    this.table = Objects.requireNonNull(table);
  }

  public Optional<Stored> find(RecoveryPublicationDiscoveryCheckpoint discovery) {
    final TableEntity entity;
    try {
      entity =
          table
              .getEntityWithResponse(discovery.partitionKey(), ROW_KEY, null, TIMEOUT, Context.NONE)
              .getValue();
    } catch (TableServiceException exception) {
      if (exception.getResponse() != null
          && exception.getResponse().getStatusCode() == 404
          && exception.getValue() != null
          && com.azure.data.tables.models.TableErrorCode.RESOURCE_NOT_FOUND.equals(
              exception.getValue().getErrorCode())) return Optional.empty();
      throw exception;
    }
    if (entity == null
        || !VERSION.equals(entity.getProperty(SCHEMA))
        || !discovery.partitionKey().equals(entity.getPartitionKey())
        || !ROW_KEY.equals(entity.getRowKey())) {
      throw new IllegalStateException("Unsupported execution checkpoint");
    }
    final RecoveryExecutionCheckpoint value;
    try {
      value =
          MAPPER.readValue((String) entity.getProperty(PAYLOAD), RecoveryExecutionCheckpoint.class);
    } catch (JsonProcessingException | IllegalArgumentException exception) {
      throw new IllegalStateException("Invalid execution checkpoint", exception);
    }
    if (!discovery.equals(value.discovery())) {
      throw new IllegalStateException(
          "Execution checkpoint belongs to a different discovery snapshot");
    }
    return Optional.of(new Stored(value, entity.getETag()));
  }

  public Stored save(RecoveryExecutionCheckpoint value, String etag) {
    final String json;
    try {
      json = MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException exception) {
      throw new IllegalArgumentException("Execution checkpoint cannot be serialized", exception);
    }
    var entity =
        new TableEntity(value.discovery().partitionKey(), ROW_KEY)
            .addProperty(SCHEMA, VERSION)
            .addProperty(PAYLOAD, json)
            .addProperty("LastFlowId", value.lastFlowId())
            .addProperty("ExaminedCandidateCount", value.examined())
            .addProperty("UpdatedAt", Instant.now().toString());
    if (etag == null) {
      table.createEntityWithResponse(entity, TIMEOUT, Context.NONE);
    } else {
      var expected = new Stored(value, etag);
      entity.addProperty("odata.etag", expected.etag());
      table.updateEntityWithResponse(
          entity, TableEntityUpdateMode.REPLACE, true, TIMEOUT, Context.NONE);
    }
    var saved = find(value.discovery()).orElseThrow();
    if (!value.equals(saved.checkpoint())) {
      throw new IllegalStateException("Execution checkpoint changed after update");
    }
    return saved;
  }
}
