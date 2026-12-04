package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import com.microsoft.azure.kusto.data.exceptions.DataClientException;
import com.microsoft.azure.kusto.data.exceptions.DataServiceException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryFlowCandidate;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationSource;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryAdxPublicationQuery;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class RecoveryPublicationBatchService {

  public sealed interface Result permits Compared, Unresolved, ComparedPublications {
    RecoveryFlowCandidate candidate();
  }

  public record Compared(
      RecoveryPublicationPresenceIndex.Comparison comparison)
      implements Result {

    @Override
    public RecoveryFlowCandidate candidate() {
      return comparison.source().candidate();
    }
  }

  public record ComparedPublications(
      RecoveryFlowCandidate candidate,
      List<RecoveryPublicationPresenceIndex.Comparison> comparisons) implements Result {
    public ComparedPublications { comparisons = List.copyOf(comparisons); }
  }

  public record Unresolved(
      RecoveryPublicationSourceSelector.Unresolved issue)
      implements Result {

    @Override
    public RecoveryFlowCandidate candidate() {
      return issue.evidence().candidate();
    }
  }

  private final RecoveryPublicationSourceInspector sourceInspector;
  private final RecoveryPublicationSourceSelector sourceSelector;
  private final RecoveryPublicationPresenceService presenceService;
  private final RecoveryFdr1PaymentEventReader xmlReader;
  private final int batchSize;

  public RecoveryPublicationBatchService(
      RecoveryPublicationSourceInspector sourceInspector,
      RecoveryPublicationSourceSelector sourceSelector,
      RecoveryPublicationPresenceService presenceService) {
    this(sourceInspector, sourceSelector, presenceService, null);
  }

  public RecoveryPublicationBatchService(RecoveryPublicationSourceInspector sourceInspector,
      RecoveryPublicationSourceSelector sourceSelector, RecoveryPublicationPresenceService presenceService,
      RecoveryFdr1PaymentEventReader xmlReader) {
    this(sourceInspector, sourceSelector, presenceService, xmlReader, RecoveryAdxPublicationQuery.MAX_PUBLICATIONS);
  }

  public RecoveryPublicationBatchService(RecoveryPublicationSourceInspector sourceInspector,
      RecoveryPublicationSourceSelector sourceSelector, RecoveryPublicationPresenceService presenceService,
      RecoveryFdr1PaymentEventReader xmlReader, int batchSize) {
    this.batchSize = RecoveryAdxPublicationQuery.validateBatchSize(batchSize);
    this.xmlReader = xmlReader;
    this.sourceInspector = Objects.requireNonNull(sourceInspector);
    this.sourceSelector = Objects.requireNonNull(sourceSelector);
    this.presenceService = Objects.requireNonNull(presenceService);
  }

  public List<Result> compare(
      LocalDate paymentDay,
      List<RecoveryFlowCandidate> candidates)
      throws IOException, DataClientException, DataServiceException {

    Objects.requireNonNull(paymentDay, "paymentDay is required");
    Objects.requireNonNull(candidates, "candidates is required");

    if (candidates.size()
        > batchSize) {
      throw new IllegalArgumentException(
          "Candidate batch exceeds the supported size");
    }

    var batch = List.copyOf(candidates);

    List<RecoveryPublicationSourceSelector.Selection> selections =
        new ArrayList<>();

    List<RecoveryPublicationSource> sources = new ArrayList<>();

    for (var candidate : batch) {
      if (!selections.isEmpty() && RecoveryWorkSlice.exhausted()) break;
      RecoveryWorkSlice.requireTimeRemaining();
      var evidence = sourceInspector.inspect(candidate);
      var selection = sourceSelector.select(evidence);

      selection = selectForDay(paymentDay, selection, evidence);
      selections.add(selection);

      if (selection
          instanceof RecoveryPublicationSourceSelector.Selected selected) {
        sources.add(selected.source());
      } else if (selection instanceof RecoveryPublicationSourceSelector.SelectedPublications group) {
        sources.addAll(group.sources());
      }
    }

    List<RecoveryPublicationPresenceIndex.Comparison> comparisons = new ArrayList<>();
    for (int start = 0; start < sources.size(); start += batchSize) {
      RecoveryWorkSlice.requireTimeRemaining();
      int end = Math.min(start + batchSize, sources.size());
      comparisons.addAll(presenceService.compare(paymentDay, List.copyOf(sources.subList(start, end))));
    }

    if (comparisons.size() != sources.size()) {
      throw new IllegalStateException(
          "Presence comparison count differs from selected source count");
    }

    return merge(paymentDay, selections, comparisons);
  }

  private RecoveryPublicationSourceSelector.Selection selectForDay(LocalDate paymentDay,
      RecoveryPublicationSourceSelector.Selection selection,
      RecoveryPublicationSourceInspector.Inspection evidence) throws IOException {
    if (!(selection instanceof RecoveryPublicationSourceSelector.SelectedPublications group)
        || xmlReader == null) return selection;
    var relevant = new ArrayList<RecoveryPublicationSource>();
    for (var source : group.sources()) {
      RecoveryWorkSlice.requireTimeRemaining();
      try (var events = xmlReader.read(paymentDay, source)) {
        if (events.findFirst().isPresent()) relevant.add(source);
      }
    }
    return relevant.isEmpty()
        ? new RecoveryPublicationSourceSelector.Unresolved(
            RecoveryPublicationSourceSelector.UnresolvedReason.XML_NO_PAYMENTS_FOR_DAY, evidence)
        : new RecoveryPublicationSourceSelector.SelectedPublications(relevant, evidence);
  }

  private static List<Result> merge(
      LocalDate paymentDay,
      List<RecoveryPublicationSourceSelector.Selection> selections,
      List<RecoveryPublicationPresenceIndex.Comparison> comparisons) {

    var iterator = comparisons.iterator();
    List<Result> results = new ArrayList<>();

    for (var selection : selections) {
      if (selection
          instanceof RecoveryPublicationSourceSelector.Selected selected) {

        results.add(new Compared(nextComparison(paymentDay, selected.source(), iterator)));
      } else if (selection instanceof RecoveryPublicationSourceSelector.SelectedPublications group) {
        var values = new ArrayList<RecoveryPublicationPresenceIndex.Comparison>();
        for (var source : group.sources()) {
          values.add(nextComparison(paymentDay, source, iterator));
        }
        results.add(new ComparedPublications(group.evidence().candidate(), values));
      } else {
        results.add(
            new Unresolved(
                (RecoveryPublicationSourceSelector.Unresolved) selection));
      }
    }

    return List.copyOf(results);
  }

  private static RecoveryPublicationPresenceIndex.Comparison nextComparison(LocalDate day,
      RecoveryPublicationSource source,
      java.util.Iterator<RecoveryPublicationPresenceIndex.Comparison> iterator) {
    var comparison = iterator.next();
    if (!day.equals(comparison.paymentDay()) || !source.equals(comparison.source())) {
      throw new IllegalStateException("Presence comparison does not match the requested source");
    }
    return comparison;
  }

}
