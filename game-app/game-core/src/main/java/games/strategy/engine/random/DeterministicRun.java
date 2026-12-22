package games.strategy.engine.random;

import games.strategy.engine.data.Unit;
import games.strategy.triplea.ai.AiRandom;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;

/**
 * Opt-in switch that removes the run-to-run entropy which otherwise makes headless AI evaluation
 * irreproducible. Off by default; normal play is entirely unaffected.
 *
 * <p>Seeding the game's dice via {@link games.strategy.engine.framework.ServerGame#setRandomSource}
 * is <em>not</em> sufficient to make two runs of the same seed agree, because the AI's decisions
 * depend on four further sources of entropy that sit outside the game's random source:
 *
 * <ol>
 *   <li><b>Battle-simulation dice.</b> {@code DummyDelegateBridge} and {@code
 *       ProDummyDelegateBridge} each construct an unseeded {@link PlainRandomSource}. The AI's
 *       predicted odds therefore differ between runs, and so do the moves it chooses.
 *   <li><b>Worker count.</b> {@code ConcurrentBattleCalculator} splits a simulation's run count
 *       across however many workers its time- and memory-based heuristic picked, so the number of
 *       available cores changes the sample the AI averages over.
 *   <li><b>Unit identity.</b> {@link games.strategy.engine.data.Unit} hashes on a {@link
 *       UUID#randomUUID()} field, so every {@code HashSet<Unit>} and {@code HashMap<Unit, ?>} in
 *       the engine and in the AI iterates in a different order each run. Unit is the only core
 *       game-data type that does this -- {@code Territory}, {@code GamePlayer} and {@code UnitType}
 *       all hash on their name, which is stable.
 *   <li><b>AI policy decisions.</b> The AI reaches for {@link Math#random()}, {@link
 *       ThreadLocalRandom} and the no-argument {@link Collections#shuffle(List)} directly when
 *       choosing which unit to buy, whether to declare war, and how many political actions to
 *       attempt. {@code ProPurchaseUtils.randomizePurchaseOption} alone re-rolls on every purchase.
 *       See {@link #nextDouble()}.
 * </ol>
 *
 * <p>When enabled, all four are pinned to the supplied seed. Two runs of the same seed then play
 * the same game, which makes a patched-vs-stock comparison <em>paired</em>: both arms share an
 * identical prefix until the first decision the patch actually changes, so the variance of the
 * difference is far smaller than the variance of either arm on its own.
 *
 * <p>A fifth source is not randomness at all but hash order: {@code ProPurchaseOption} defines no
 * {@code hashCode}, so the {@code HashMap}s keyed by it iterate in identity-hash order and decide
 * which unit a given random draw buys. That one is fixed at its two call sites -- {@code
 * ProPurchaseUtils.randomizePurchaseOption} sorts, and {@code ProPurchaseOptionMap} uses
 * insertion-ordered sets -- rather than here.
 *
 * <p><b>This changes how the bot plays</b>, because iteration orders and simulation dice differ
 * from an unseeded run. That is harmless for evaluation, where both arms run under the same
 * setting, but results measured here are not directly comparable to results measured without it.
 *
 * <p><b>Determinism assumes single-threaded play.</b> The unit-id sequence is atomic, so it is
 * safe, but only reproducible if units are created in a fixed order -- which holds while one game
 * runs at a time on one thread. The battle calculator keeps running in parallel; see {@link
 * #workerCount()} for why it is pinned rather than serialised.
 */
public final class DeterministicRun {

  private static volatile boolean enabled = false;
  private static volatile long baseSeed = 0L;
  private static final AtomicLong unitIdSequence = new AtomicLong();

  // Opt-in (eval runner --rng keyed): unit ids keyed on the game step, the way W22 keys the policy
  // draws. With one game-wide sequence, an arm that creates a different number of units in, say,
  // the German purchase step shifts the id -- and so the hash order -- of every unit any player
  // creates afterwards, re-ordering HashSet<Unit> iteration engine-wide for the rest of the game.
  // Keyed per step, a difference in unit count stays inside the step that made it. Off by
  // default, so runs made without it reproduce unchanged. Units created before the first step
  // (map parsing) still come from the game-wide sequence.
  private static volatile boolean stepKeyedUnitIds = false;
  private static final Object unitIdLock = new Object();
  private static boolean stepUnitIdKeyActive = false;
  private static long stepUnitIdKey = 0L;
  private static long stepUnitIdSequence = 0L;

  // Diagnostic: unit ids handed out from a thread other than the one that enabled the run.
  // getAndIncrement() is atomic, so the TOTAL is stable, but which thread receives which id is
  // not -- and Unit hashes on its id, so a racing assignment silently reorders every
  // HashMap<Unit, ?> in the AI. That would be intermittent, which is what the evidence shows.
  private static volatile Thread owningThread = null;
  private static final AtomicLong offThreadUnitIds = new AtomicLong();
  private static volatile String firstOffThreadTrace = null;

  // Rolling fingerprint of every odds estimate handed to the AI, in call order. Two runs that
  // agree on the board but disagree here have a non-reproducible calculator, which is invisible
  // from the board until it finally flips a decision several rounds later.
  private static final AtomicLong oddsCalls = new AtomicLong();
  private static final Object oddsDumpLock = new Object();
  private static final java.io.PrintWriter oddsDump = openOddsDump();

  private static java.io.PrintWriter openOddsDump() {
    final String path = System.getProperty("triplea.ai.ptv.oddsDump");
    if (path == null || path.isBlank()) {
      return null;
    }
    try {
      return new java.io.PrintWriter(new java.io.BufferedWriter(new java.io.FileWriter(path)));
    } catch (final java.io.IOException e) {
      throw new IllegalStateException("Cannot open odds dump at " + path, e);
    }
  }

  /** Flushes the odds dump; the JVM may exit before the buffer drains otherwise. */
  public static void flushOddsDump() {
    synchronized (oddsDumpLock) {
      if (oddsDump != null) {
        oddsDump.flush();
      }
    }
  }

  private static final AtomicLong oddsRollingHash = new AtomicLong();

  // Per-game diagnostic tripwires, reset by enable(). Non-zero means the AI decided on missing or
  // corrupted odds at some point in the game: an empty worker pool returns AggregateResults(0)
  // whose win percent is NaN, a cancelled worker returns fewer simulations than it was assigned,
  // and a stopped ProOddsCalculator answers every query with an all-zero result for the rest of
  // that AI's life. All three are invisible on the board and in the log of a sharded run, so the
  // eval runner writes these counters into the CSV row and refuses to score a contaminated game.
  private static final AtomicLong emptyPoolResults = new AtomicLong();
  private static final AtomicLong degradedPoolBuilds = new AtomicLong();
  private static final AtomicLong truncatedCalcRuns = new AtomicLong();
  private static final AtomicLong stoppedCalcQueries = new AtomicLong();

  private static final Object policyLock = new Object();
  private static SplittableRandom policyRandom = new SplittableRandom(0L);

  // W22: the game-step-scoped policy stream, re-seeded from (baseSeed, round, step name) at the
  // start of every step. Before this, turn-level policy draws (purchase randomization, politics,
  // tech, AbstractAi choices) came from one global sequence for the whole game, so a candidate
  // that made one extra purchase draw in round 2 re-phased every later draw of every player --
  // which is why paired seeds measured no tighter than unpaired ones (SD of paired diffs 2.83 vs
  // arm SD ~2, W2 shakedown). Step-keying contains a draw-count change to the step it happens
  // in: the British round-5 politics draws are the same in both arms even when the German
  // round-2 purchase count differs. Draws within one step remain a sequence (callers sample
  // distributions repeatedly and must not get the same answer twice); the global stream below
  // stays as the fallback for anything drawn outside a step.
  private static SplittableRandom stepPolicyRandom = null;

  // A thread-confined policy stream, installed for the duration of one battle simulation.
  //
  // DummyPlayer extends AbstractAi, so a simulated battle makes AbstractAi's policy draws --
  // retreat decisions, casualty shuffles -- and those simulations run on several worker threads
  // at once. Sharing one global sequence between them is thread-safe but not reproducible: the
  // draws are handed out in whatever order the threads happen to arrive, so a worker sees a
  // different value on different runs even though the totals match. That produced identical
  // inputs and roll counts with differing win percentages.
  //
  // Scoping the stream to the simulation, seeded from that simulation's own seed, makes each
  // battle's draws depend only on the battle -- not on how the workers interleaved.
  private static final ThreadLocal<SplittableRandom> scopedPolicyRandom = new ThreadLocal<>();

  /**
   * Installs a simulation-scoped policy stream on this thread. Always pair with {@link #endScope}.
   */
  public static SplittableRandom beginScope(final long seed) {
    if (!enabled) {
      return null;
    }
    // Returns the previous value rather than assuming there was none: endScope's remove() would
    // destroy an enclosing scope, and every draw after it would silently fall back to the shared
    // global stream -- reintroducing exactly the cross-thread ordering dependence this scoping
    // exists to remove. Nesting is not obviously reachable today, but the failure is invisible and
    // the guard is free.
    final SplittableRandom previous = scopedPolicyRandom.get();
    scopedPolicyRandom.set(new SplittableRandom(mix64(seed ^ 0x9E3779B97F4A7C15L)));
    return previous;
  }

  /** Removes the simulation-scoped stream, restoring the shared one for this thread. */
  public static void endScope(final SplittableRandom previous) {
    if (previous == null) {
      scopedPolicyRandom.remove();
    } else {
      scopedPolicyRandom.set(previous);
    }
  }

  /**
   * Re-seeds the step-scoped policy stream at the start of a game step (W22). Keyed on the round
   * and the step name -- which carries the player ({@code germansPurchase}) -- so the draws a step
   * sees depend only on which step it is, never on how many draws earlier steps consumed. {@link
   * String#hashCode} is specified by the JLS and stable across JVMs. Called by {@code ServerGame}
   * on the game thread; no-op unless a deterministic run is active.
   */
  public static void beginStepPolicyScope(final int round, final String stepName) {
    if (!enabled) {
      return;
    }
    synchronized (policyLock) {
      stepPolicyRandom =
          new SplittableRandom(seedFor(mix64(round * 0x9E3779B97F4A7C15L + stepName.hashCode())));
    }
    synchronized (unitIdLock) {
      stepUnitIdKey = mix64(round * 0x9E3779B97F4A7C15L + stepName.hashCode());
      stepUnitIdKeyActive = true;
      stepUnitIdSequence = 0L;
    }
  }

  /**
   * Turns step-keyed unit ids on or off for subsequent games. Set once per run, before {@link
   * #enable}; it stays set across games so every game of a run uses the same scheme.
   */
  public static void setStepKeyedUnitIds(final boolean on) {
    stepKeyedUnitIds = on;
  }

  public static boolean stepKeyedUnitIds() {
    return stepKeyedUnitIds;
  }

  /**
   * Deliberately a machine-independent constant rather than a fraction of the core count, so that
   * two runs of a seed agree across machines and across {@code -PptvEvalCores} settings.
   */
  private static final int DEFAULT_WORKER_COUNT = 4;

  // -Dtriplea.ai.ptv.workers=1 pins the pool to a single worker. Used as a bisect: if one
  // worker reproduces exactly, the fault is in cross-worker interaction; if it still
  // diverges, it is inside a single simulation. Either answer halves the search.
  private static volatile int workerCount = readWorkerCountProperty();

  private static int readWorkerCountProperty() {
    final String configured = System.getProperty("triplea.ai.ptv.workers");
    if (configured == null || configured.isBlank()) {
      return DEFAULT_WORKER_COUNT;
    }
    final int parsed = Integer.parseInt(configured.trim());
    if (parsed < 1) {
      throw new IllegalArgumentException("worker count must be >= 1, got " + parsed);
    }
    return parsed;
  }

  private DeterministicRun() {}

  /** Pins every entropy source listed above to {@code seed} and restarts the unit-id sequence. */
  public static void enable(final long seed) {
    baseSeed = seed;
    unitIdSequence.set(0L);
    owningThread = Thread.currentThread();
    oddsCalls.set(0L);
    oddsRollingHash.set(0L);
    offThreadUnitIds.set(0L);
    firstOffThreadTrace = null;
    emptyPoolResults.set(0L);
    degradedPoolBuilds.set(0L);
    truncatedCalcRuns.set(0L);
    stoppedCalcQueries.set(0L);
    synchronized (policyLock) {
      policyRandom = new SplittableRandom(seed ^ 0x2545F4914F6CDD1DL);
      stepPolicyRandom = null;
    }
    synchronized (unitIdLock) {
      stepUnitIdKeyActive = false;
      stepUnitIdKey = 0L;
      stepUnitIdSequence = 0L;
    }
    enabled = true;
    // Upstream's replay seams (#15225). Every AI policy draw and unit id upstream code makes goes
    // through them, including Hard Beta code this class has never seen, so pinning them here is
    // what keeps a merged engine deterministic without patching each new call site.
    AiRandom.setSource(() -> POLICY_RANDOM);
    Unit.setIdSource(DeterministicRun::newUnitId);
  }

  /**
   * The AI policy stream as a {@link Random}, for upstream's {@link AiRandom} seam. Each draw comes
   * from the same stream {@link #nextDouble} uses: the thread's simulation scope if one is open,
   * else the current step's stream, else the game-wide one.
   */
  private static final Random POLICY_RANDOM =
      Random.from(
          new RandomGenerator() {
            @Override
            public long nextLong() {
              return nextPolicyLong();
            }
          });

  private static long nextPolicyLong() {
    final SplittableRandom scoped = scopedPolicyRandom.get();
    if (scoped != null) {
      return scoped.nextLong();
    }
    synchronized (policyLock) {
      return stepPolicyRandom != null ? stepPolicyRandom.nextLong() : policyRandom.nextLong();
    }
  }

  /**
   * Replaces {@link Math#random()} in AI policy decisions -- which unit to buy, whether to declare
   * war, how many actions to attempt in a turn.
   *
   * <p>Unlike {@link #seedFor}, this is a <em>sequence</em>, not a context-keyed draw, because
   * these callers sample a distribution repeatedly within one turn and would otherwise get the same
   * answer every time. Since W22 the sequence is scoped to the current game step (see {@link
   * #beginStepPolicyScope}), so it is position-dependent only <em>within</em> a step: a patch that
   * changes how many purchase draws a player makes no longer shifts any draw outside that step.
   * Battle-simulation dice, which dominate the AI's randomness, are context-keyed per simulation
   * and keep their pairing regardless.
   */
  public static double nextDouble() {
    if (!enabled) {
      return Math.random();
    }
    final SplittableRandom scoped = scopedPolicyRandom.get();
    if (scoped != null) {
      return scoped.nextDouble();
    }
    synchronized (policyLock) {
      return stepPolicyRandom != null ? stepPolicyRandom.nextDouble() : policyRandom.nextDouble();
    }
  }

  /** Replaces {@code ThreadLocalRandom.current().nextInt(bound)} in AI policy decisions. */
  public static int nextInt(final int bound) {
    if (!enabled) {
      return ThreadLocalRandom.current().nextInt(bound);
    }
    final SplittableRandom scoped = scopedPolicyRandom.get();
    if (scoped != null) {
      return scoped.nextInt(bound);
    }
    synchronized (policyLock) {
      return stepPolicyRandom != null
          ? stepPolicyRandom.nextInt(bound)
          : policyRandom.nextInt(bound);
    }
  }

  /** Replaces {@code ThreadLocalRandom.current().nextFloat()} in AI policy decisions. */
  public static float nextFloat() {
    if (!enabled) {
      return ThreadLocalRandom.current().nextFloat();
    }
    final SplittableRandom scoped = scopedPolicyRandom.get();
    if (scoped != null) {
      return (float) scoped.nextDouble();
    }
    synchronized (policyLock) {
      return (float)
          (stepPolicyRandom != null ? stepPolicyRandom.nextDouble() : policyRandom.nextDouble());
    }
  }

  /**
   * Replaces {@link Collections#shuffle(List)}, whose no-argument form draws from a shared unseeded
   * generator. The AI shuffles its candidate actions before picking among them, so an unseeded
   * shuffle alone is enough to make two runs of a seed diverge.
   */
  public static void shuffle(final List<?> list) {
    if (!enabled) {
      Collections.shuffle(list);
      return;
    }
    final long shuffleSeed;
    final SplittableRandom scoped = scopedPolicyRandom.get();
    if (scoped != null) {
      shuffleSeed = scoped.nextLong();
    } else {
      synchronized (policyLock) {
        shuffleSeed =
            stepPolicyRandom != null ? stepPolicyRandom.nextLong() : policyRandom.nextLong();
      }
    }
    Collections.shuffle(list, new Random(shuffleSeed));
  }

  /**
   * How many battle-calculator workers to use while pinned. Stock code sizes the pool from
   * wall-clock copy time, free memory and {@code availableProcessors()}, all of which vary run to
   * run; since the simulation count is split across the pool, that alone changes what the AI
   * predicts.
   *
   * <p>A <em>fixed</em> count is what determinism needs -- not a single worker. Forcing one worker
   * also works but costs roughly 5x in wall clock, which defeats the point of making evaluation
   * cheap enough to run often. Pinning the count instead keeps the parallelism and is strictly
   * better than today's "remember to pass the same -PptvEvalCores" discipline, because it no longer
   * depends on the machine.
   */
  public static int workerCount() {
    return workerCount;
  }

  /** Overrides the pinned worker count. Must match across any runs being compared. */
  public static void setWorkerCount(final int count) {
    if (count < 1) {
      throw new IllegalArgumentException("worker count must be >= 1, got " + count);
    }
    workerCount = count;
  }

  /**
   * How many unit ids have been issued since {@link #enable}. Diagnostic only.
   *
   * <p>A run that reproduces must consume ids in lockstep with its twin. Comparing this per step
   * localises a divergence to the moment the two runs stopped agreeing on how many units to create,
   * which is typically far earlier -- and far more specific -- than the first visible difference on
   * the board.
   */
  public static long unitIdsIssued() {
    return unitIdSequence.get();
  }

  /**
   * Folds one odds estimate into the rolling fingerprint. Called on the game thread after the
   * parallel workers have been aggregated, so the fold order is the AI's call order.
   */
  public static void recordOddsResult(final long resultHash) {
    if (!enabled) {
      return;
    }
    oddsCalls.incrementAndGet();
    oddsRollingHash.updateAndGet(current -> mix64(current * 31L + resultHash));
  }

  /**
   * Appends one odds call's arguments and answer to the dump file named by {@code
   * -Dtriplea.ai.ptv.oddsDump=<path>}. Off unless that property is set, since a full game makes
   * tens of thousands of calls.
   */
  public static void recordOddsCall(final String description) {
    if (!enabled || oddsDump == null) {
      return;
    }
    synchronized (oddsDumpLock) {
      oddsDump.println(oddsCalls.get() + " " + description);
    }
  }

  /** True when {@code -Dtriplea.ai.ptv.oddsDump} is set and per-call descriptions will be kept. */
  public static boolean isOddsDumpEnabled() {
    return enabled && oddsDump != null;
  }

  /** The calculator answered with no results at all (empty worker pool); the AI saw NaN odds. */
  public static void recordEmptyPoolResult() {
    if (enabled) {
      emptyPoolResults.incrementAndGet();
    }
  }

  /** A worker-pool build was cancelled or failed while a game was live. */
  public static void recordDegradedPoolBuild() {
    if (enabled) {
      degradedPoolBuilds.incrementAndGet();
    }
  }

  /** A worker returned fewer simulations than assigned because it was cancelled mid-loop. */
  public static void recordTruncatedCalcRun() {
    if (enabled) {
      truncatedCalcRuns.incrementAndGet();
    }
  }

  /** A stopped ProOddsCalculator answered a battle query with the all-zero result. */
  public static void recordStoppedCalcQuery() {
    if (enabled) {
      stoppedCalcQueries.incrementAndGet();
    }
  }

  public static long emptyPoolResults() {
    return emptyPoolResults.get();
  }

  public static long degradedPoolBuilds() {
    return degradedPoolBuilds.get();
  }

  public static long truncatedCalcRuns() {
    return truncatedCalcRuns.get();
  }

  public static long stoppedCalcQueries() {
    return stoppedCalcQueries.get();
  }

  public static long oddsCalls() {
    return oddsCalls.get();
  }

  public static long oddsHash() {
    return oddsRollingHash.get();
  }

  /** How many unit ids were issued off the enabling thread. Non-zero means the ids race. */
  public static long offThreadUnitIds() {
    return offThreadUnitIds.get();
  }

  /** Stack trace of the first off-thread unit creation, or null if there was none. */
  public static String firstOffThreadTrace() {
    return firstOffThreadTrace;
  }

  /** Restores stock behaviour. Call between games so a leaked flag cannot affect normal play. */
  public static void disable() {
    enabled = false;
    AiRandom.setSource(null);
    Unit.setIdSource(null);
    synchronized (policyLock) {
      stepPolicyRandom = null;
    }
  }

  public static boolean isEnabled() {
    return enabled;
  }

  /**
   * Derives a stable simulation seed from a caller-supplied hash of the thing being simulated.
   *
   * <p>Deliberately keyed on <em>what</em> is being simulated rather than on a call counter: the
   * same battle then draws the same dice in both arms of a comparison, even if the patched bot has
   * made a different number of calculator calls beforehand. A counter would shift every subsequent
   * stream on the first extra call and destroy the pairing.
   */
  public static long seedFor(final long contextHash) {
    return mix64(baseSeed * 0x9E3779B97F4A7C15L + contextHash);
  }

  /**
   * Returns the id for a newly created {@link games.strategy.engine.data.Unit} -- a random UUID
   * normally, or a reproducible one drawn from the seeded sequence when enabled.
   */
  public static UUID newUnitId() {
    if (!enabled) {
      return UUID.randomUUID();
    }
    if (Thread.currentThread() != owningThread) {
      offThreadUnitIds.incrementAndGet();
      if (firstOffThreadTrace == null) {
        final StringBuilder trace = new StringBuilder(Thread.currentThread().getName());
        for (final StackTraceElement frame : Thread.currentThread().getStackTrace()) {
          trace.append(System.lineSeparator()).append("    at ").append(frame);
        }
        firstOffThreadTrace = trace.toString();
      }
    }
    // The game-wide count always advances, so unitIdsIssued() means the same in both schemes.
    final long sequenceNumber = unitIdSequence.getAndIncrement();
    if (stepKeyedUnitIds) {
      synchronized (unitIdLock) {
        if (stepUnitIdKeyActive) {
          // A different high-bits constant from the game-wide scheme, so a step-keyed id cannot
          // collide with one issued during map parsing.
          return new UUID(
              mix64(mix64(baseSeed ^ 0x3C6EF372FE94F82BL) + stepUnitIdKey),
              mix64(stepUnitIdSequence++));
        }
      }
    }
    // The low bits are mixed rather than sequential so that UUID.hashCode() still spreads well,
    // and hash-ordered collections do not degenerate into insertion order.
    return new UUID(mix64(baseSeed ^ 0x5851F42D4C957F2DL), mix64(sequenceNumber));
  }

  /** The splitmix64 finalizer, as used by {@link java.util.SplittableRandom}. */
  private static long mix64(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}
