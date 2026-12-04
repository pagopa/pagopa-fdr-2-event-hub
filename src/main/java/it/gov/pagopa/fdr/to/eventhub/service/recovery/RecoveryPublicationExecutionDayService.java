package it.gov.pagopa.fdr.to.eventhub.service.recovery;

import com.microsoft.azure.kusto.data.exceptions.DataClientException;
import com.microsoft.azure.kusto.data.exceptions.DataServiceException;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryExecutionCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryCheckpoint;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationDiscoveryItem;
import it.gov.pagopa.fdr.to.eventhub.model.recovery.RecoveryPublicationExecution;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryExecutionCheckpointRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryCheckpointRepository;
import it.gov.pagopa.fdr.to.eventhub.repository.recovery.RecoveryPublicationDiscoveryPageRepository;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class RecoveryPublicationExecutionDayService {

  public enum Status {
    COMPLETED,
    PAUSED,
    BLOCKED_UNRESOLVED,
    BLOCKED_UNCERTAIN
  }

  public record DayResult(
      UUID jobId,
      LocalDate day,
      Status status,
      long examinedPublications,
      long sentPublications,
      long presentPublications,
      long unresolvedPublications,
      long uncertainPublications,
      long lastExaminedFlowId) {
  }

  private final RecoveryPublicationDiscoveryCheckpointRepository checkpoints;
  private final RecoveryPublicationDiscoveryPageRepository pages;
  private final RecoveryPublicationExecutionService executions;
  private final int pageSize;
  private final RecoveryExecutionCheckpointRepository executionCheckpoints;

  public RecoveryPublicationExecutionDayService(
      RecoveryPublicationDiscoveryCheckpointRepository checkpoints,
      RecoveryPublicationDiscoveryPageRepository pages,
      RecoveryPublicationExecutionService executions,
      int pageSize) {

    this(checkpoints, pages, executions, pageSize, null);
  }

  public RecoveryPublicationExecutionDayService(
      RecoveryPublicationDiscoveryCheckpointRepository checkpoints,
      RecoveryPublicationDiscoveryPageRepository pages,
      RecoveryPublicationExecutionService executions,
      int pageSize,
      RecoveryExecutionCheckpointRepository executionCheckpoints) {

    this.executionCheckpoints = executionCheckpoints;
    this.checkpoints =
        Objects.requireNonNull(checkpoints, "checkpoints is required");

    this.pages =
        Objects.requireNonNull(pages, "pages is required");

    this.executions =
        Objects.requireNonNull(executions, "executions is required");

    if (pageSize < 1 || pageSize > 100) {
      throw new IllegalArgumentException(
          "pageSize must be between 1 and 100");
    }

    this.pageSize = pageSize;
  }

  public DayResult execute(
      UUID jobId,
      LocalDate day,
      BooleanSupplier shouldContinue,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {

    Objects.requireNonNull(jobId, "jobId is required");
    Objects.requireNonNull(day, "day is required");
    Objects.requireNonNull(shouldContinue, "shouldContinue is required");
    Objects.requireNonNull(requireOwnership, "requireOwnership is required");

    var checkpoint =
        loadCheckpoint(jobId, day, requireOwnership);

    // A verified, fully present day needs no item scan or send checks.
    if (checkpoint.absentCandidateCount() == 0
        && checkpoint.unresolvedCandidateCount() == 0
        && checkpoint.presentCandidateCount() == checkpoint.candidateCount()) {
      return new DayResult(
          jobId,
          day,
          Status.COMPLETED,
          checkpoint.candidateCount(),
          0,
          checkpoint.candidateCount(),
          0,
          0,
          checkpoint.lastFlowId());
    }

    var store = new ProgressStore(checkpoint, requireOwnership);
    var progress = store.restore();

    while (canContinue(shouldContinue, requireOwnership)) {
      if (RecoveryWorkSlice.exhausted()) {
        store.save(progress.snapshot());
        RecoveryWorkSlice.yieldIfExhausted();
      }
      var page =
          List.copyOf(
              pages.findPage(
                  jobId,
                  day,
                  progress.lastFlowId,
                  pageSize));

      requireOwnership.run();

      if (page.isEmpty()) {
        return progress.finish();
      }

      validatePage(page, progress);

      var stopped = processPage(page, progress, store, shouldContinue, requireOwnership);
      if (stopped.isPresent()) return stopped.orElseThrow();
      store.save(progress.snapshot());
    }

    store.save(progress.snapshot());
    return progress.result(Status.PAUSED);
  }

  private Optional<DayResult> processPage(
      List<RecoveryPublicationDiscoveryItem> page,
      Progress progress,
      ProgressStore store,
      BooleanSupplier shouldContinue,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {
    for (var item : page) {
        if (!canContinue(shouldContinue, requireOwnership)) {
        store.save(progress.snapshot());
        return Optional.of(progress.result(Status.PAUSED));
      }
      if (processRestartableItem(item, progress, store, requireOwnership)) {
        return Optional.of(progress.result(Status.BLOCKED_UNCERTAIN));
      }
    }
    return Optional.empty();
  }

  private boolean processRestartableItem(
      RecoveryPublicationDiscoveryItem item,
      Progress progress,
      ProgressStore store,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {
    var before = progress.snapshot();
    try {
      RecoveryWorkSlice.yieldIfExhausted();
      return processItem(item, progress, requireOwnership);
    } catch (RecoveryWorkSlice.Yield yielded) {
      // A partial XML group resumes from the same candidate; its SENT records remain durable.
      store.save(before);
      throw yielded;
    }
  }

  private RecoveryPublicationDiscoveryCheckpoint loadCheckpoint(
      UUID jobId,
      LocalDate day,
      Runnable requireOwnership) {

    requireOwnership.run();

    var found = checkpoints.find(jobId, day);

    requireOwnership.run();

    var checkpoint =
        found.orElseThrow(
                () -> new IllegalStateException(
                    "Publication discovery checkpoint is missing"))
            .checkpoint();

    if (!jobId.equals(checkpoint.jobId())
        || !day.equals(checkpoint.day())
        || checkpoint.status()
            != RecoveryPublicationDiscoveryCheckpoint.Status.DISCOVERED) {

      throw new IllegalStateException(
          "Execution requires completed discovery for the requested day");
    }

    return checkpoint;
  }

  private static boolean canContinue(
      BooleanSupplier shouldContinue,
      Runnable requireOwnership) {

    requireOwnership.run();
    boolean allowed = shouldContinue.getAsBoolean();
    requireOwnership.run();

    return allowed;
  }

  private void validatePage(
      List<RecoveryPublicationDiscoveryItem> page,
      Progress progress) {

    var checkpoint = progress.checkpoint;

    if (page.size() > pageSize
        || page.size()
            > checkpoint.candidateCount() - progress.examined) {

      throw new IllegalStateException(
          "Discovery page exceeds the expected execution range");
    }

    long previous = progress.lastFlowId;

    for (var item : page) {
      long flowId = item.candidate().flowId();

      if (!checkpoint.jobId().equals(item.jobId())
          || !checkpoint.day().equals(item.day())
          || flowId <= previous
          || flowId > checkpoint.lastFlowId()) {

        throw new IllegalStateException(
            "Discovery page contains an unexpected publication");
      }

      previous = flowId;
    }
  }

  private boolean processItem(
      RecoveryPublicationDiscoveryItem item,
      Progress progress,
      Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {

    if (item.outcome() instanceof RecoveryPublicationDiscoveryItem.Publications group) {
      return processPublications(item, group, progress, requireOwnership);
    }

    if (item.outcome() instanceof RecoveryPublicationDiscoveryItem.Compared compared
        && compared.source().hasSessionScope()
        && !progress.publicationSessions.add(compared.source().executionRowKey())) {
      if (compared.status() == RecoveryPublicationDiscoveryItem.Status.ABSENT) progress.absentSeen++;
      else progress.presentSeen++;
      progress.examined++;
      progress.lastFlowId = item.candidate().flowId();
      return false;
    }
    boolean uncertain = false;

    switch (item.outcome().status()) {
      case ABSENT -> {
        var execution = executions.execute(item, requireOwnership);

        requireOwnership.run();
        validateExecution(item, execution);

        progress.absentSeen++;

        switch (execution.status()) {
          case SENT -> progress.sent++;
          case SKIPPED_PRESENT -> progress.present++;
          case UNCERTAIN -> {
            progress.uncertain++;
            uncertain = true;
          }
          default -> throw new IllegalStateException(
              "Publication execution returned a non-final outcome");
        }
      }

      case PRESENT_UNVERIFIED -> {
        progress.presentSeen++;
        progress.present++;
      }

      case UNRESOLVED -> progress.unresolved++;
    }

    progress.examined++;
    progress.publicationsExamined++;
    progress.lastFlowId = item.candidate().flowId();

    return uncertain;
  }

  private boolean processPublications(RecoveryPublicationDiscoveryItem item,
      RecoveryPublicationDiscoveryItem.Publications group, Progress progress, Runnable requireOwnership)
      throws IOException, DataClientException, DataServiceException {
    for (var publication : item.publicationItems()) {
      var source = ((RecoveryPublicationDiscoveryItem.Compared) publication.outcome()).source();
      if (!progress.publicationSessions.add(source.executionRowKey())) continue;
      RecoveryWorkSlice.yieldIfExhausted();
      requireOwnership.run();
      var childProgress = new Progress(progress.checkpoint);
      boolean uncertain = processItem(publication, childProgress, requireOwnership);
      progress.sent += childProgress.sent;
      progress.present += childProgress.present;
      progress.uncertain += childProgress.uncertain;
      progress.publicationsExamined += childProgress.publicationsExamined;
      if (uncertain) {
        progress.lastFlowId = item.candidate().flowId();
        return true;
      }
    }
    if (group.status() == RecoveryPublicationDiscoveryItem.Status.ABSENT) progress.absentSeen++;
    else progress.presentSeen++;
    progress.examined++;
    progress.lastFlowId = item.candidate().flowId();
    return false;
  }

  private static void validateExecution(
      RecoveryPublicationDiscoveryItem item,
      RecoveryPublicationExecution execution) {

    var compared =
        (RecoveryPublicationDiscoveryItem.Compared) item.outcome();

    if (!item.jobId().equals(execution.jobId())
        || !item.day().equals(execution.day())
        || !compared.source().samePublicationAs(execution.source())) {

      throw new IllegalStateException(
          "Execution result belongs to a different publication");
    }
  }

  private final class ProgressStore {
    private final RecoveryPublicationDiscoveryCheckpoint checkpoint;
    private final Runnable ownership;
    private RecoveryExecutionCheckpointRepository.Stored stored;

    private ProgressStore(RecoveryPublicationDiscoveryCheckpoint checkpoint, Runnable ownership) {
      this.checkpoint = checkpoint;
      this.ownership = ownership;
      if (executionCheckpoints != null) {
        ownership.run();
        stored = executionCheckpoints.find(checkpoint).orElse(null);
        ownership.run();
      }
    }

    private Progress restore() {
      var progress = new Progress(checkpoint);
      if (stored != null) progress.restore(stored.checkpoint());
      return progress;
    }

    private void save(RecoveryExecutionCheckpoint snapshot) {
      if (executionCheckpoints == null) return;
      ownership.run();
      stored = executionCheckpoints.save(snapshot, stored == null ? null : stored.etag());
      ownership.run();
      java.util.logging.Logger.getLogger(RecoveryPublicationExecutionDayService.class.getName())
          .info(
              () ->
                  "Recovery execution checkpoint: jobId=%s, day=%s, examined=%d/%d, lastFlowId=%d"
                      .formatted(
                          checkpoint.jobId(),
                          checkpoint.day(),
                          snapshot.examined(),
                          checkpoint.candidateCount(),
                          snapshot.lastFlowId()));
    }
  }

  private static final class Progress {

    private final RecoveryPublicationDiscoveryCheckpoint checkpoint;

    private long examined;
    private long publicationsExamined;
    private final java.util.Set<String> publicationSessions = new java.util.HashSet<>();
    private long absentSeen;
    private long presentSeen;
    private long sent;
    private long present;
    private long unresolved;
    private long uncertain;
    private long lastFlowId;

    private Progress(
        RecoveryPublicationDiscoveryCheckpoint checkpoint) {

      this.checkpoint = checkpoint;
    }

    private RecoveryExecutionCheckpoint snapshot() {
      return new RecoveryExecutionCheckpoint(
          checkpoint,
          examined,
          absentSeen,
          presentSeen,
          unresolved,
          publicationsExamined,
          sent,
          present,
          uncertain,
          lastFlowId);
    }

    private void restore(RecoveryExecutionCheckpoint saved) {
      examined = saved.examined();
      absentSeen = saved.absentSeen();
      presentSeen = saved.presentSeen();
      unresolved = saved.unresolved();
      publicationsExamined = saved.publicationsExamined();
      sent = saved.sent();
      present = saved.present();
      uncertain = saved.uncertain();
      lastFlowId = saved.lastFlowId();
    }

    private DayResult finish() {
      if (examined != checkpoint.candidateCount()
          || absentSeen != checkpoint.absentCandidateCount()
          || presentSeen != checkpoint.presentCandidateCount()
          || unresolved != checkpoint.unresolvedCandidateCount()
          || lastFlowId != checkpoint.lastFlowId()) {

        throw new IllegalStateException(
            "Stored discovery items do not match the completed checkpoint");
      }

      return result(
          unresolved == 0
              ? Status.COMPLETED
              : Status.BLOCKED_UNRESOLVED);
    }

    private DayResult result(Status status) {
      return new DayResult(
          checkpoint.jobId(),
          checkpoint.day(),
          status,
          publicationsExamined,
          sent,
          present,
          unresolved,
          uncertain,
          lastFlowId);
    }
  }
}
