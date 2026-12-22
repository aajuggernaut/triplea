package games.strategy.triplea.odds.calculator;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.Territory;
import games.strategy.engine.data.TerritoryEffect;
import games.strategy.engine.data.Unit;
import games.strategy.engine.framework.GameDataManager;
import games.strategy.engine.framework.GameDataUtils;
import games.strategy.engine.random.DeterministicRun;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;

/**
 * Concurrent wrapper class for the OddsCalculator. It spawns multiple worker threads and splits up
 * the run count across these workers. This is mainly to be used by AIs since they call the
 * OddsCalculator a lot.
 */
@Slf4j
public class ConcurrentBattleCalculator implements IBattleCalculator {
  private static final int MAX_THREADS = Runtime.getRuntime().availableProcessors();

  private final List<BattleCalculator> workers = new CopyOnWriteArrayList<>();
  // do not let calc be set up til data is set
  private volatile boolean isDataSet = false;
  // shortcut setting of previous game data if we are trying to set it to a new one, or shutdown
  private final AtomicInteger cancelCurrentOperation = new AtomicInteger(0);
  // do not let setting of game data happen multiple times while we offload creating workers and
  // copying data to a different thread
  private CompletableFuture<Boolean> latchWorkerThreadsCreation =
      CompletableFuture.completedFuture(false);

  // do not let setting of game data happen at same time
  private final Object mutexSetGameData = new Object();
  // do not let multiple calculations or setting calc data happen at same time
  private final Object mutexCalcIsRunning = new Object();

  private final Function<byte[], BattleCalculator> battleCalculatorFactory;

  public ConcurrentBattleCalculator() {
    this(BattleCalculator::new);
  }

  // Visible for testing; lets tests inject a factory that simulates worker construction failures.
  ConcurrentBattleCalculator(final Function<byte[], BattleCalculator> battleCalculatorFactory) {
    this.battleCalculatorFactory = battleCalculatorFactory;
  }

  /** Return value may be ignored. Exceptions are being handled properly. */
  public CompletableFuture<Boolean> setGameData(@Nullable final GameData data) {
    // cancel any current setting of data
    cancelCurrentOperation.decrementAndGet();
    // cancel any existing calcing (it won't stop immediately, just quicker)
    cancel();
    synchronized (mutexSetGameData) {
      waitForGameDataReady();
      latchWorkerThreadsCreation =
          CompletableFuture.supplyAsync(() -> setGameDataInternal(data))
              .exceptionally(
                  throwable -> {
                    log.error("Error while trying to set GameData", throwable);
                    return false;
                  });
      return latchWorkerThreadsCreation;
    }
  }

  private boolean setGameDataInternal(@Nullable final GameData data) {
    synchronized (mutexCalcIsRunning) {
      cancel();
      cancelCurrentOperation.incrementAndGet();
      // Reset eagerly so a thrown createWorkers leaves isDataSet=false rather than a stale true.
      isDataSet = false;
      try {
        isDataSet = createWorkers(data);
      } catch (final RuntimeException e) {
        workers.clear();
        throw e;
      }
      return isDataSet;
    }
  }

  private void waitForGameDataReady() {
    synchronized (mutexSetGameData) {
      try {
        // since setting data takes place on a different thread, this is our token. wait on it since
        // we could have exited the synchronized block already.
        latchWorkerThreadsCreation.get();
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (ExecutionException e) {
        throw new IllegalStateException("CompletableFuture should handle all exceptions", e);
      }
    }
  }

  // use both time and memory left to determine how many copies to make
  private static int getThreadsToUse(
      final long timeToCopyInMillis, final long memoryUsedBeforeCopy) {
    if (DeterministicRun.isEnabled()) {
      // The run count is split across workers, so worker count decides how many simulations each
      // seeded worker performs -- and this method's own answer depends on wall-clock timing and
      // free memory, neither of which repeats. A pinned count is reproducible without giving up
      // the parallelism.
      return DeterministicRun.workerCount();
    }
    if (timeToCopyInMillis > 20_000 || MAX_THREADS == 1) {
      // just use 1 thread if we took more than 20 seconds to copy
      return 1;
    }
    final Runtime runtime = Runtime.getRuntime();
    final long usedMemoryAfterCopy = runtime.totalMemory() - runtime.freeMemory();
    // we cannot predict how the gc works
    final long memoryLeftBeforeMax =
        runtime.maxMemory() - Math.max(usedMemoryAfterCopy, memoryUsedBeforeCopy);
    // make sure it is a decent size
    final long memoryUsedByCopy = Math.max(100_000, (usedMemoryAfterCopy - memoryUsedBeforeCopy));
    // regardless of how stupid the gc is we leave some memory left over just in case
    final int numberOfTimesWeCanCopyMax =
        Math.max(1, (int) Math.min(Integer.MAX_VALUE, (memoryLeftBeforeMax / memoryUsedByCopy)));

    if (timeToCopyInMillis > 3000) {
      // use half the number of threads available if we took more than 3 seconds to copy
      return Math.min(numberOfTimesWeCanCopyMax, Math.max(1, (MAX_THREADS / 2)));
    }
    // use all threads
    return Math.min(numberOfTimesWeCanCopyMax, MAX_THREADS);
  }

  private boolean createWorkers(@Nullable final GameData data) {
    workers.clear();
    if (data != null && cancelCurrentOperation.get() >= 0) {
      // see how long 1 copy takes (some games can get REALLY big)
      final long startTime = System.currentTimeMillis();
      final long startMemory =
          Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
      final byte[] serializedData;
      try (GameData.Unlocker ignored = data.acquireWriteLock()) {
        // Serialize the data, then release lock on it so game can continue (ie: we don't want to
        // lock on it while we copy it 16 times).
        serializedData =
            GameDataUtils.gameDataToBytes(data, GameDataManager.Options.forBattleCalculator())
                .orElse(null);
        if (serializedData == null) {
          // Serialization failed (plausible under memory pressure); the pool stays empty and
          // every subsequent calculate() returns the NaN-odds empty result.
          DeterministicRun.recordDegradedPoolBuild();
          return false;
        }
      }
      if (cancelCurrentOperation.get() >= 0) {
        // Create the first battle calc on the current thread to measure the end-to-end copy time.
        workers.add(battleCalculatorFactory.apply(serializedData));
        int threadsToUse = getThreadsToUse((System.currentTimeMillis() - startTime), startMemory);
        // Now, create the remaining ones in parallel.
        IntStream remainingWorkers = IntStream.range(1, threadsToUse).parallel();
        if (!DeterministicRun.isEnabled()) {
          // Abandons building the rest of the pool when a cancel is already in flight, which saves
          // work during shutdown. Deliberately skipped under DeterministicRun: the run count is
          // split across whatever pool exists, so a partially built pool is a different pool and
          // gives the AI a different odds estimate. Pinning getThreadsToUse() is not enough on its
          // own -- this filter was silently reducing a pinned pool of 4 to 1, which made the same
          // seed reproduce on some runs and not others.
          remainingWorkers = remainingWorkers.filter(j -> cancelCurrentOperation.get() >= 0);
        }
        workers.addAll(
            remainingWorkers
                .mapToObj(j -> battleCalculatorFactory.apply(serializedData))
                .collect(Collectors.toList()));
        // Assigned after the fact: the stream above is parallel and may be short-circuited by
        // cancellation, so position in the list -- not creation order -- is the stable identity.
        for (int j = 0; j < workers.size(); j++) {
          workers.get(j).setWorkerIndex(j);
        }
        if (DeterministicRun.isEnabled() && workers.size() != DeterministicRun.workerCount()) {
          // The parallel stream above is filtered on a cancellation flag, so a concurrent
          // cancel silently yields a smaller pool. The run count is split across the pool, so
          // that changes the AI's simulation sample on some runs and not others.
          DeterministicRun.recordDegradedPoolBuild();
          log.warn(
              "PTVDIAG-POOL degraded to {} workers, expected {}",
              workers.size(),
              DeterministicRun.workerCount());
        }
      }
    }
    if (cancelCurrentOperation.get() < 0 || data == null) {
      // we could have cancelled while setting data, so clear the workers again if so
      workers.clear();
      // Deliberately NOT recorded as a degraded build: a cancelled exit here is the routine
      // supersede pattern -- every prepareData() rebind cancels the still-queued previous build,
      // ~6 times per round in normal play. The harmful outcomes are covered elsewhere: a failed
      // serialization is recorded above, and a calculate() that actually runs against an empty
      // pool is recorded as an empty-pool result.
      return false;
    }
    // should make sure that all workers have their game data set before
    // we can call calculate and other things
    return true;
  }

  /**
   * Concurrently calculates odds using the OddsCalculatorWorker. It uses Executor to process the
   * results. Then waits for all the future results and combines them together.
   */
  @Override
  public AggregateResults calculate(
      final GamePlayer attacker,
      final GamePlayer defender,
      final Territory location,
      final Collection<Unit> attacking,
      final Collection<Unit> defending,
      final Collection<Unit> bombarding,
      final Collection<TerritoryEffect> territoryEffects,
      final boolean retreatWhenOnlyAirLeft,
      final int runCount) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      final long start = System.currentTimeMillis();
      if (!isDataSet || workers.isEmpty()) {
        DeterministicRun.recordEmptyPoolResult();
        if (DeterministicRun.isEnabled()) {
          log.warn(
              "PTVDIAG-EMPTY calculate() returned no results (isDataSet={}, workers={});"
                  + " the AI is deciding with no odds estimate at all",
              isDataSet,
              workers.size());
        }
        // we could have attempted to set a new game data, while the old one was still being set,
        // causing it to abort with null data
        return new ListBackedAggregateResults(0);
      }
      // Drawn up front and indexed by worker, rather than each worker pulling its own share from
      // inside the parallel stream. The distributor hands the remainder to whoever calls first, so
      // pulling from within the stream let thread scheduling decide which worker did the extra
      // simulation -- and each worker seeds its dice from its own index. The split is identical
      // either way; only the assignment becomes stable.
      final var runCountDistributor = new RunCountDistributor(runCount, workers.size());
      final int[] runCounts = new int[workers.size()];
      for (int i = 0; i < runCounts.length; i++) {
        runCounts[i] = runCountDistributor.nextRunCount();
      }
      // Kept per worker before merging, so a divergence can be attributed to one worker rather
      // than only to the combined figure. Merging still happens in worker order.
      final List<AggregateResults> perWorker =
          IntStream.range(0, workers.size())
              .parallel()
              .mapToObj(
                  i ->
                      // Note: Although we're running in parallel, the data passed in does not
                      // get modified, so no copies are necessary. Also, the outer calculate()
                      // call is synchronous, so there's no problem if the caller later modifies
                      // the collections that were provided.
                      workers
                          .get(i)
                          .calculate(
                              attacker,
                              defender,
                              location,
                              attacking,
                              defending,
                              bombarding,
                              territoryEffects,
                              retreatWhenOnlyAirLeft,
                              runCounts[i]))
              .collect(Collectors.toList());
      final ListBackedAggregateResults results =
          new ListBackedAggregateResults(
              perWorker.stream()
                  .map(AggregateResults::getResults)
                  .flatMap(Collection::stream)
                  .collect(Collectors.toList()));
      results.setTime(System.currentTimeMillis() - start);
      if (DeterministicRun.isOddsDumpEnabled()) {
        // Inputs as well as outputs. The fingerprint alone proves the AI got different odds but
        // not whether it asked a different question; comparing the arguments separates "the
        // calculator is unreliable" from "the AI derived a different battle", which need
        // opposite fixes.
        //
        // Guarded on the dump being configured, not merely on determinism: this block sorts and
        // joins every unit collection on every call, inside the calculator mutex, and a game
        // makes tens of thousands of calls. recordOddsCall would discard the string anyway when
        // no dump file is set; building it eagerly was pure hot-path cost in every scored run.
        DeterministicRun.recordOddsCall(
            location.getName()
                + "|atk="
                + (attacker == null ? "-" : attacker.getName())
                + "|def="
                + (defender == null ? "-" : defender.getName())
                + "|A="
                + describe(attacking)
                + "|D="
                + describe(defending)
                + "|B="
                + describe(bombarding)
                + "|runCount="
                + runCount
                + "|workers="
                + workers.size()
                + "|air="
                + retreatWhenOnlyAirLeft
                + "|perWorker="
                + perWorker.stream()
                    .map(
                        r ->
                            r.getResults().size()
                                + ":"
                                + r.getAttackerWinPercent()
                                + "@"
                                + r.getRunThreadName())
                    .collect(Collectors.joining(","))
                + "  ->  win="
                + results.getAttackerWinPercent()
                + " rolls="
                + results.getRollCount());
      }
      if (DeterministicRun.isEnabled()) {
        // Hashed on the figures the AI actually reads, not on the raw battle list: those are
        // what drive decisions, and they are stable to describe. Always on under determinism
        // (it is the reproducibility fingerprint), unlike the per-call dump above.
        long hash = Double.doubleToLongBits(results.getAttackerWinPercent());
        hash = hash * 31L + Double.doubleToLongBits(results.getDefenderWinPercent());
        hash = hash * 31L + Double.doubleToLongBits(results.getAverageAttackingUnitsLeft());
        hash = hash * 31L + Double.doubleToLongBits(results.getAverageDefendingUnitsLeft());
        hash = hash * 31L + Double.doubleToLongBits(results.getAverageBattleRoundsFought());
        hash = hash * 31L + results.getRollCount();
        DeterministicRun.recordOddsResult(hash);
      }
      return results;
    }
  }

  /**
   * Order-independent description of a unit collection: sorted counts of type/hits/damage. Sorted
   * deliberately -- the caller's ordering is not something it guarantees, so including it would
   * report noise as a difference.
   */
  private static String describe(final Collection<Unit> units) {
    return units.stream()
        .map(u -> u.getType().getName() + ":" + u.getHits() + ":" + u.getUnitDamage())
        .sorted()
        .collect(Collectors.joining(","));
  }

  public void setKeepOneAttackingLandUnit(final boolean bool) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setKeepOneAttackingLandUnit(bool);
      }
    }
  }

  public void setAmphibious(final boolean bool) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setAmphibious(bool);
      }
    }
  }

  @Override
  public void setRetreatAfterRound(final int value) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setRetreatAfterRound(value);
      }
    }
  }

  public void setRetreatAfterXUnitsLeft(final int value) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setRetreatAfterXUnitsLeft(value);
      }
    }
  }

  public void setAttackerOrderOfLosses(final String attackerOrderOfLosses) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setAttackerOrderOfLosses(attackerOrderOfLosses);
      }
    }
  }

  public void setDefenderOrderOfLosses(final String defenderOrderOfLosses) {
    waitForGameDataReady();
    synchronized (mutexCalcIsRunning) {
      for (final BattleCalculator worker : workers) {
        worker.setDefenderOrderOfLosses(defenderOrderOfLosses);
      }
    }
  }

  // not on purpose, we need to be able to cancel at any time
  public void cancel() {
    for (final BattleCalculator worker : workers) {
      worker.cancel();
    }
  }
}
