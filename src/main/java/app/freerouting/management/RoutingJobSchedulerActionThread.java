package app.freerouting.management;

import app.freerouting.Freerouting;
import app.freerouting.autoroute.BatchAutorouter;
import app.freerouting.autoroute.BatchAutorouterV19;
import app.freerouting.autoroute.BatchOptimizer;
import app.freerouting.autoroute.NamedAlgorithm;
import app.freerouting.autoroute.events.BoardUpdatedEvent;
import app.freerouting.autoroute.events.BoardUpdatedEventListener;
import app.freerouting.board.RoutingBoard;
import app.freerouting.core.BoardFileDetails;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.RoutingJobState;
import app.freerouting.core.RoutingStage;
import app.freerouting.core.StoppableThread;
import app.freerouting.core.scoring.BoardStatistics;
import app.freerouting.core.scoring.RoutingQuality;
import app.freerouting.io.FileFormat;
import app.freerouting.logger.FRLogger;
import app.freerouting.settings.RouterSettings;
import app.freerouting.util.TextManager;
import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.time.Instant;

/**
 * Used for running an action in a separate thread, that can be stopped by the
 * user. This typically represents an action that is triggered by job scheduler
 */
public class RoutingJobSchedulerActionThread extends StoppableThread {

  private final long MAX_TIMEOUT = 24 * 60 * 60; // 24 hours
  private final int GRACE_PERIOD = 30; // 30 seconds
  private static final String FANOUT_PIN_ORDER_AUTO = "auto";
  private static final int DISTANCE_FIRST_NETLESS_SMD_THRESHOLD = 10;
  private static final String[] DEFAULT_ADAPTIVE_FANOUT_PIN_ORDERS = {
      "distance_to_closest_on_net",
      "inner_first",
      "outer_first"
  };
  private static final String[] NETLESS_HEAVY_ADAPTIVE_FANOUT_PIN_ORDERS = {
      "distance_to_closest_on_net",
      "inner_first",
      "outer_first"
  };
  RoutingJob job;

  public RoutingJobSchedulerActionThread(RoutingJob job) {
    this.job = job;
  }

  @Override
  protected void thread_action() {
    job.startedAt = Instant.now();
    boolean fanoutTimedOut = false;
    boolean optimizerTimedOut = false;
    // Use ISO standard time format
    job.logInfo("Job '" + job.shortName + "' started at " + job.startedAt.toString() + ".");

    // check if we need to check for timeout
    Long timeout = TextManager.parseTimespanString(job.routerSettings.jobTimeoutString);
    if (timeout != null) {
      // maximize the timeout to 24 hours
      if (timeout > MAX_TIMEOUT) {
        timeout = MAX_TIMEOUT;
      }

      job.timeoutAt = job.startedAt.plusSeconds(timeout);
    }

    // Start a new thread that will monitor the job thread
    Thread monitorThread = new Thread(() -> {
      while ((job != null) && (job.thread != null)) {

        try {
          Thread.sleep(1000);
        } catch (InterruptedException e) {
          e.printStackTrace();
        }

        if (job.state == RoutingJobState.RUNNING || job.state == RoutingJobState.STOPPING) {
          // Get the CPU time and memory usage of the job thread
          this.monitorCpuAndMemoryUsage(job);

          // Check for timeout
          if (!Instant
              .now()
              .isBefore(job.timeoutAt)) {

            // signal the job thread to stop, and wait gracefully for up to 30 seconds for
            // it
            job.thread.requestStop();
            while ((job.state == RoutingJobState.RUNNING) && Instant
                .now()
                .isBefore(job.timeoutAt.plusSeconds(GRACE_PERIOD))) {
              try {
                Thread.sleep(1000);
              } catch (InterruptedException e) {
                e.printStackTrace();
              }
            }
            job.state = RoutingJobState.TIMED_OUT;
          }
        }
      }
    });
    monitorThread.setDaemon(true);
    monitorThread.start();

    // start the routing task if needed
    if (job.routerSettings.getRunRouter() && (job.routerSettings.maxPasses == null || job.routerSettings.maxPasses >= 0)) {
      job.stage = RoutingStage.ROUTING;

      BoardUpdatedEventListener boardUpdatedEventListener = new BoardUpdatedEventListener() {
        @Override
        public void onBoardUpdatedEvent(BoardUpdatedEvent event) {
          setJobOutput(job);
        }
      };

      // Select router implementation based on algorithm setting
      NamedAlgorithm router;
      String algorithm = job.routerSettings.algorithm;
      Instant sessionStartTime = null;
      int initialUnroutedCount = 0;

      if (RouterSettings.ALGORITHM_V19.equals(algorithm)) {
        job.logInfo("Using v1.9 router algorithm: " + algorithm);
        router = new BatchAutorouterV19(job);
        router.addBoardUpdatedEventListener(boardUpdatedEventListener);
        runRouter(router);
        sessionStartTime = ((BatchAutorouterV19) router).getSessionStartTime();
        initialUnroutedCount = ((BatchAutorouterV19) router).getInitialUnroutedCount();
      } else {
        if (!RouterSettings.ALGORITHM_CURRENT.equals(algorithm)) {
          job.logWarning("The algorithm '" + algorithm + "' is not supported. The default algorithm '"
              + RouterSettings.ALGORITHM_CURRENT + "' will be used instead.");
          job.routerSettings.algorithm = RouterSettings.ALGORITHM_CURRENT;
        }
        if (shouldRunAdaptiveFanout(job)) {
          AdaptiveRoutingResult adaptiveResult = runAdaptiveCurrentRouter(boardUpdatedEventListener);
          sessionStartTime = adaptiveResult.sessionStartTime();
          initialUnroutedCount = adaptiveResult.initialUnroutedCount();
        } else {
          router = new BatchAutorouter(job);
          router.addBoardUpdatedEventListener(boardUpdatedEventListener);
          runRouter(router);
          sessionStartTime = ((BatchAutorouter) router).getSessionStartTime();
          initialUnroutedCount = ((BatchAutorouter) router).getInitialUnroutedCount();
        }
      }

      if (sessionStartTime != null) {
        Instant sessionEndTime = Instant.now();
        long totalSeconds = java.time.Duration.between(sessionStartTime, sessionEndTime).getSeconds();
        double totalTime = totalSeconds
            + (java.time.Duration.between(sessionStartTime, sessionEndTime).getNano() / 1000000000.0);

        var finalStats = job.board.get_statistics();

        String completionStatus = "completed:";
        // Check for timeout explicitly because job.state might not be updated to
        // TIMED_OUT yet due to race conditions
        boolean isTimedOut = (job.state == RoutingJobState.TIMED_OUT) ||
            ((job.timeoutAt != null) && !Instant.now().isBefore(job.timeoutAt) && job.thread.isStopRequested());

        if (isTimedOut) {
          completionStatus = "completed with timeout:";
        } else if (job.thread.isStopRequested()) {
          completionStatus = "interrupted:";
          if (job.isCancelledByUser()) {
            completionStatus = "cancelled:";
          }
        }

        String sessionSummary = String.format(java.util.Locale.US,
            "Auto-routing stage %s started with %d unrouted nets, completed in %.2f seconds, final score: %s, using %.2f total CPU seconds, %.2f GB total allocated, and %.1f MB peak heap usage.",
            completionStatus,
            initialUnroutedCount,
            totalTime,
            FRLogger.formatScore(finalStats.getNormalizedScore(job.routerSettings.scoring),
                finalStats.connections.incompleteCount, finalStats.clearanceViolations.totalCount),
            job.resourceUsage.cpuTimeUsed,
            job.resourceUsage.maxMemoryUsed / 1024.0f,
            job.resourceUsage.peakMemoryUsed);

        job.logInfo(sessionSummary);
      }

      job.stage = RoutingStage.IDLE;
    } else if (job.routerSettings.isFanoutEnabled()) {
      // Headless fanout-only mode: run the fanout pre-pass and skip autorouter passes.
      job.stage = RoutingStage.ROUTING;
      Integer originalMaxPasses = job.routerSettings.maxPasses;
      try {
        job.routerSettings.maxPasses = 0;
        BatchAutorouter batchRouter = new BatchAutorouter(job);
        batchRouter.runBatchLoop();
        fanoutTimedOut = batchRouter.isFanoutTimedOut();
        setJobOutput(job);
      } finally {
        job.routerSettings.maxPasses = originalMaxPasses;
      }
      job.stage = RoutingStage.IDLE;
    }

    if (job.routerSettings.getRunOptimizer()) {
      job.stage = RoutingStage.OPTIMIZATION;
      // start the optimizer task
      BatchOptimizer optimizer = new BatchOptimizer(job);
      optimizer.addBoardUpdatedEventListener(new BoardUpdatedEventListener() {
        @Override
        public void onBoardUpdatedEvent(BoardUpdatedEvent event) {
          setJobOutput(job);
        }
      });
      optimizer.runBatchLoop();
      optimizerTimedOut = optimizer.isTimedOut();
      job.stage = RoutingStage.IDLE;
    }

    // Board-updated events provide useful partial output during routing, but final cleanup
    // can run after the last event. Serialize once more so CLI/API output matches job.board.
    if (job.board != null) {
      setJobOutput(job);
    }

    job.finishedAt = Instant.now();
    if (job.state == RoutingJobState.RUNNING) {
      job.state = RoutingJobState.COMPLETED;
      Freerouting.globalSettings.statistics.incrementJobsCompleted();
    } else if (job.state == RoutingJobState.STOPPING) {
      if (job.isCancelledByUser()) {
        job.state = RoutingJobState.CANCELLED;
      } else {
        job.state = RoutingJobState.COMPLETED;
      }
    }

    long durationMs = java.time.Duration.between(job.startedAt, job.finishedAt).toMillis();
    double durationSec = durationMs / 1000.0;
    StringBuilder details = new StringBuilder();
    if (fanoutTimedOut) {
      details.append(" (fanout stage timed out)");
    }
    if (optimizerTimedOut) {
      details.append(" (optimizer stage timed out)");
    }
    job.logInfo("Job '" + job.shortName + "' finished with state: " + job.state.toString() + details.toString() +
        " (elapsed: " + FRLogger.formatDuration(durationSec) + ", finished at UTC: " + job.finishedAt.toString() + ").");
  }

  private void runRouter(NamedAlgorithm router) {
    if (router instanceof BatchAutorouter batchRouter) {
      batchRouter.runBatchLoop();
    } else if (router instanceof BatchAutorouterV19 batchRouterV19) {
      batchRouterV19.runBatchLoop();
    }
  }

  private boolean shouldRunAdaptiveFanout(RoutingJob job) {
    if (job == null || job.board == null || job.routerSettings == null) {
      return false;
    }
    if (!job.routerSettings.isFanoutEnabled() || job.board.get_smd_pins().isEmpty()) {
      return false;
    }
    String pinSortingOrder = job.routerSettings.fanout != null ? job.routerSettings.fanout.pinSortingOrder : null;
    return pinSortingOrder == null || FANOUT_PIN_ORDER_AUTO.equals(pinSortingOrder);
  }

  private AdaptiveRoutingResult runAdaptiveCurrentRouter(BoardUpdatedEventListener boardUpdatedEventListener) {
    Instant adaptiveStartTime = Instant.now();
    int initialUnroutedCount = new BoardStatistics(job.board).connections.incompleteCount;
    RoutingBoard originalBoard = job.board.deepCopy();
    RouterSettings originalSettings = job.routerSettings.clone();
    RoutingBoard bestBoard = null;
    RouterSettings bestSettings = null;
    RoutingQuality bestQuality = null;
    String bestOrder = null;

    String[] fanoutPinOrders = getAdaptiveFanoutPinOrders(originalBoard);
    job.logInfo("Adaptive fanout routing enabled; testing pin orders: "
        + String.join(", ", fanoutPinOrders) + ".");

    for (String pinOrder : fanoutPinOrders) {
      job.thread.clear_stop_auto_router_request();
      if (job.thread.isStopRequested() || job.state == RoutingJobState.TIMED_OUT) {
        break;
      }

      RoutingBoard candidateBoard = originalBoard.deepCopy();
      if (candidateBoard == null) {
        job.logWarning("Unable to copy the original board for adaptive fanout candidate '" + pinOrder + "'.");
        continue;
      }

      RouterSettings candidateSettings = originalSettings.clone();
      candidateSettings.fanout.pinSortingOrder = pinOrder;
      job.board = candidateBoard;
      job.routerSettings = candidateSettings;

      job.logInfo("Adaptive fanout candidate '" + pinOrder + "' started.");
      BatchAutorouter candidateRouter = new BatchAutorouter(job);
      candidateRouter.addBoardUpdatedEventListener(boardUpdatedEventListener);
      candidateRouter.runBatchLoop();
      job.thread.clear_stop_auto_router_request();

      BoardStatistics candidateStats = job.board.get_statistics();
      RoutingQuality candidateQuality = RoutingQuality.of(candidateStats, candidateSettings.scoring);
      job.logInfo("Adaptive fanout candidate '" + pinOrder + "' completed with score "
          + FRLogger.formatScore(candidateQuality.normalizedScore(),
              candidateQuality.incompleteCount(),
              candidateQuality.clearanceViolationCount())
          + ".");

      if (bestQuality == null || candidateQuality.isBetterThan(bestQuality)) {
        bestBoard = job.board.deepCopy();
        bestSettings = candidateSettings.clone();
        bestQuality = candidateQuality;
        bestOrder = pinOrder;
        job.logDebug("Adaptive fanout candidate '" + pinOrder + "' is the new best candidate ("
            + candidateQuality.toSummaryString() + ").");
      } else {
        job.logDebug("Adaptive fanout candidate '" + pinOrder + "' rejected by quality gate. Candidate: "
            + candidateQuality.toSummaryString() + "; best: " + bestQuality.toSummaryString() + ".");
      }
      if (bestQuality.incompleteCount() == 0 && bestQuality.clearanceViolationCount() == 0) {
        job.logInfo("Adaptive fanout found a fully routed, DRC-clean candidate; skipping remaining candidates.");
        break;
      }
    }

    job.routerSettings = originalSettings;

    if (bestBoard != null && bestSettings != null && bestQuality != null) {
      job.board = bestBoard;
      job.routerSettings.fanout.pinSortingOrder = FANOUT_PIN_ORDER_AUTO;
      job.logInfo("Adaptive fanout selected candidate '" + bestOrder + "' with score "
          + FRLogger.formatScore(bestQuality.normalizedScore(),
              bestQuality.incompleteCount(),
              bestQuality.clearanceViolationCount())
          + ".");
    } else {
      job.board = originalBoard;
      job.logWarning("Adaptive fanout did not produce a candidate board; restored the original board.");
    }

    setJobOutput(job);
    return new AdaptiveRoutingResult(adaptiveStartTime, initialUnroutedCount);
  }

  private record AdaptiveRoutingResult(Instant sessionStartTime, int initialUnroutedCount) {
  }

  private String[] getAdaptiveFanoutPinOrders(RoutingBoard board) {
    long netlessSmdPinCount = board.get_smd_pins().stream()
        .filter(pin -> pin.net_count() == 0)
        .count();
    if (netlessSmdPinCount > DISTANCE_FIRST_NETLESS_SMD_THRESHOLD) {
      return NETLESS_HEAVY_ADAPTIVE_FANOUT_PIN_ORDERS;
    }
    return DEFAULT_ADAPTIVE_FANOUT_PIN_ORDERS;
  }

  private void monitorCpuAndMemoryUsage(RoutingJob job) {
    try {
      // Get the ThreadMXBean instance and cast it to com.sun.management.ThreadMXBean
      ThreadMXBean threadMXBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();

      // Get all live thread IDs
      long[] threadIds = threadMXBean.getAllThreadIds();

      // Iterate through the thread IDs and get memory usage
      for (long threadId : threadIds) {
        if (threadId == job.thread.threadId()) {
          // CPU time and memory usage
          float cpuTime = threadMXBean.getThreadCpuTime(threadId) / 1000.0f / 1000.0f / 1000.0f;

          // Enable thread memory allocation measurement
          threadMXBean.setThreadAllocatedMemoryEnabled(true);

          // Get the thread's allocated memory in bytes
          long allocatedMemory = threadMXBean.getThreadAllocatedBytes(threadId);
          float allocatedMB = allocatedMemory / (1024.0f * 1024.0f);

          // Update the job's resource usage
          // Fix: Use assignment instead of accumulation for total time, as
          // getThreadCpuTime returns cumulative time
          // Note: This only tracks the main thread. Worker threads add their stats
          // separately.
          job.resourceUsage.cpuTimeUsed = cpuTime;
          // Fix: maxMemoryUsed represents total allocated bytes here, so we accumulate if
          // we track partials,
          // but here it tracks the monotonically increasing allocation of the main
          // thread.
          job.resourceUsage.maxMemoryUsed = allocatedMB;
        }
      }

      // Track peak heap memory usage across all threads
      java.lang.management.MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
      long heapUsed = memoryMXBean.getHeapMemoryUsage().getUsed();
      float heapUsedMB = heapUsed / (1024.0f * 1024.0f);

      // Update peak memory if current usage is higher
      if (heapUsedMB > job.resourceUsage.peakMemoryUsed) {
        job.resourceUsage.peakMemoryUsed = heapUsedMB;
      }
    } catch (Throwable t) {
      // java.management or jdk.management module may not be available in minimal JRE builds;
      // resource usage stats will remain at their current values.
    }
  }

  private void setJobOutput(RoutingJob job) {
    if (job.output == null) {
      job.output = new BoardFileDetails(job.board);
      job.output.addUpdatedEventListener(_ -> job.fireOutputUpdatedEvent());
      String outputBaseName = (job.input != null) ? job.input.getFilenameWithoutExtension() : job.name;
      if (job.input != null && job.input.format == FileFormat.JSON) {
        job.output.format = FileFormat.JSON;
        job.output.setFilename(outputBaseName + ".json");
      } else {
        job.output.format = FileFormat.SES;
        job.output.setFilename(outputBaseName + ".ses");
      }
    }

    // save the result to the output field
    if (job.output.format == FileFormat.JSON) {
      try {
        String jsonStr = app.freerouting.io.kicad.KiCadJsonWriter.write(job.board, job.name);
        job.output.setData(jsonStr.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      } catch (Exception e) {
        FRLogger.error("Couldn't save the JSON output into the job object.", e);
      }
    } else if (job.output.format == FileFormat.SES) {
      HeadlessBoardManager boardManager = new HeadlessBoardManager(job);
      boardManager.replaceRoutingBoard(job.board);

      // Save the SES file after the auto-router has finished
      try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
        if (boardManager.saveAsSpecctraSessionSes(baos, job.name)) {
          job.output.setData(baos.toByteArray());
        }
      } catch (Exception e) {
        FRLogger.error("Couldn't save the SES output into the job object.", e);
      }
    }
  }

}
