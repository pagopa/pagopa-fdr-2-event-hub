package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import com.microsoft.azure.kusto.data.exceptions.DataClientException;
import com.microsoft.azure.kusto.data.exceptions.DataServiceException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryItem;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryAdxPublicationQuery;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryItemRepository;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

public final class RecoveryPublicationPageService {

  public static final int MAX_DISCOVERY_PAGE_SIZE = 10_000;

  private final RecoveryPublicationDiscoveryItemRepository itemRepository;
  private final RecoveryPublicationBatchService batchService;
  private final RecoveryPublicationDiscoveryItemFactory itemFactory;
  private final int adxBatchSize;
  private static final int ITEM_READ_BATCH_SIZE = 100;

  public RecoveryPublicationPageService(
      RecoveryPublicationDiscoveryItemRepository itemRepository,
      RecoveryPublicationBatchService batchService,
      RecoveryPublicationDiscoveryItemFactory itemFactory) {

    this(itemRepository, batchService, itemFactory, RecoveryAdxPublicationQuery.MAX_PUBLICATIONS);
  }

  public RecoveryPublicationPageService(RecoveryPublicationDiscoveryItemRepository itemRepository,
      RecoveryPublicationBatchService batchService, RecoveryPublicationDiscoveryItemFactory itemFactory,
      int adxBatchSize) {
    this.adxBatchSize = RecoveryAdxPublicationQuery.validateBatchSize(adxBatchSize);
    this.itemRepository = Objects.requireNonNull(itemRepository);
    this.batchService = Objects.requireNonNull(batchService);
    this.itemFactory = Objects.requireNonNull(itemFactory);
  }

  public List<RecoveryPublicationDiscoveryItem> process(
      UUID jobId,
      LocalDate day,
      List<RecoveryFlowCandidate> candidates,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {

    Objects.requireNonNull(jobId, "jobId is required");
    Objects.requireNonNull(day, "day is required");
    Objects.requireNonNull(candidates, "candidates is required");
    Objects.requireNonNull(requireOwnership, "requireOwnership is required");

    if (candidates.size() > MAX_DISCOVERY_PAGE_SIZE) {
      throw new IllegalArgumentException(
          "Candidate page exceeds the supported size");
    }

    var page = List.copyOf(candidates);

    if (page.isEmpty()) {
      return List.of();
    }

    List<RecoveryPublicationDiscoveryItem> results = new ArrayList<>(page.size());
    for (int start = 0; start < page.size(); start += adxBatchSize) {
      int end = Math.min(start + adxBatchSize, page.size());
      var batch = processBatch(jobId, day, page.subList(start, end), requireOwnership);
      results.addAll(batch);
      if (batch.size() != end - start || RecoveryWorkSlice.exhausted()) break;
    }
    return List.copyOf(results);
  }

  private List<RecoveryPublicationDiscoveryItem> processBatch(
      UUID jobId,
      LocalDate day,
      List<RecoveryFlowCandidate> page,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {

    var saved = readSavedItems(jobId, day, page, requireOwnership);

    var missing =
        page.stream()
            .filter(candidate -> !saved.containsKey(candidate.flowId()))
            .toList();

    if (!missing.isEmpty()) {
      var items =
          discoverMissing(jobId, day, missing, requireOwnership);

      for (var item : items) {
        RecoveryWorkSlice.requireTimeRemaining();
        requireOwnership.run();

        var persisted = itemRepository.createOrRead(item);

        requireOwnership.run();

        saved.put(
            persisted.item().candidate().flowId(),
            persisted.item());
      }
    }

    List<RecoveryPublicationDiscoveryItem> prefix = new ArrayList<>();
    for (var candidate : page) {
      var item = saved.get(candidate.flowId());
      if (item == null) break;
      prefix.add(item);
    }
    return List.copyOf(prefix);
  }

  private Map<Long, RecoveryPublicationDiscoveryItem> readSavedItems(UUID jobId, LocalDate day,
      List<RecoveryFlowCandidate> page, Runnable requireOwnership) {
    Map<Long, RecoveryPublicationDiscoveryItem> saved = new HashMap<>();
    for (int start = 0; start < page.size(); start += ITEM_READ_BATCH_SIZE) {
      RecoveryWorkSlice.requireTimeRemaining();
      requireOwnership.run();
      int end = Math.min(start + ITEM_READ_BATCH_SIZE, page.size());
      saved.putAll(itemRepository.findForPage(jobId, day, page.subList(start, end)));
      requireOwnership.run();
    }
    return saved;
  }

  private List<RecoveryPublicationDiscoveryItem> discoverMissing(
      UUID jobId,
      LocalDate day,
      List<RecoveryFlowCandidate> missing,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {

    requireOwnership.run();

    var results = batchService.compare(day, missing);

    requireOwnership.run();

    if (results.isEmpty()
        || results.size() > missing.size()
        || (results.size() != missing.size() && !RecoveryWorkSlice.exhausted())) {
      throw new IllegalStateException(
          "Discovery result count differs from missing candidate count");
    }

    for (int index = 0; index < results.size(); index++) {
      if (!missing.get(index).equals(results.get(index).candidate())) {
        throw new IllegalStateException(
            "Discovery results do not match candidate order and identity");
      }
    }

    // Validate and convert every result before starting persistence.
    return results.stream()
        .map(result -> itemFactory.create(jobId, day, result))
        .toList();
  }
}
