package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import com.microsoft.azure.kusto.data.exceptions.DataClientException;
import com.microsoft.azure.kusto.data.exceptions.DataServiceException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryAdxPublicationQuery;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryAdxRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class RecoveryPublicationPresenceService {

  private final RecoveryAdxRepository repository;
  private final int batchSize;

  public RecoveryPublicationPresenceService(
      RecoveryAdxRepository repository) {

    this(repository, RecoveryAdxPublicationQuery.MAX_PUBLICATIONS);
  }

  public RecoveryPublicationPresenceService(RecoveryAdxRepository repository, int batchSize) {
    this.batchSize = RecoveryAdxPublicationQuery.validateBatchSize(batchSize);
    this.repository =
        Objects.requireNonNull(repository, "repository is required");
  }

  public List<RecoveryPublicationPresenceIndex.Comparison> compare(
      LocalDate paymentDay,
      List<RecoveryPublicationSource> sources)
      throws DataClientException, DataServiceException {

    Objects.requireNonNull(paymentDay, "paymentDay is required");
    Objects.requireNonNull(sources, "sources is required");

    if (sources.size() > batchSize) {
      throw new IllegalArgumentException(
          "sources must contain at most "
              + batchSize
              + " entries");
    }

    var batch = List.copyOf(sources);

    if (batch.isEmpty()) {
      return List.of();
    }

    var publicationIds =
        batch.stream()
            .map(source -> UUID.fromString(source.sessionId()))
            .distinct()
            .toList();

    var presences =
        repository.findPublicationsByDay(
            paymentDay, publicationIds);

    var index =
        new RecoveryPublicationPresenceIndex(
            paymentDay, presences);

    return batch.stream()
        .map(index::compare)
        .toList();
  }
}