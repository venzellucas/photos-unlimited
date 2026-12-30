package app.photos.unlimited;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Works through the reclaim queue. A temporary network or Google failure waits and tries again
 * instead of ending the run, and never lets a second original be touched while one is between
 * "original removed" and "replacement confirmed". Pure Java, so every failure is unit-tested.
 */
final class ReclaimLoop {
  interface Queue {
    /** Unfinished jobs; those whose original may be gone come first. */
    List<ReclaimEngine.Job> pending();

    void cancelQueued();
  }

  interface Hooks {
    /** Before each item: throws InterruptedIOException when the run must stop. */
    void check() throws IOException;

    void progress(int done, int total);

    void waiting(ReclaimEngine.Job job, String message);

    void retrying(IOException cause);

    /** After an item was worked on without an error. */
    void after();
  }

  enum End {
    FINISHED,
    /** Work is left; the caller should schedule another run. */
    LATER,
    CHARGED,
    ATTENTION
  }

  /** {@code moved}: at least one item changed state, so another run is worthwhile. */
  record Result(End end, ReclaimEngine.Job job, IOException cause, boolean moved) {}

  /** Consecutive temporary failures before the run gives up for now (about 10 minutes). */
  static final int MAX_FAILURES = 8;

  /** After this many failures an item that Google still holds steps aside for this run. */
  static final int MAX_ITEM_FAILURES = 3;

  private final ReclaimEngine engine;
  private final Queue queue;
  private final Hooks hooks;
  private final ReclaimEngine.Clock clock;

  ReclaimLoop(ReclaimEngine engine, Queue queue, Hooks hooks, ReclaimEngine.Clock clock) {
    this.engine = engine;
    this.queue = queue;
    this.hooks = hooks;
    this.clock = clock;
  }

  /**
   * True for failures that waiting can fix. A socket timeout is an InterruptedIOException in Java
   * but is not a pause; every other InterruptedIOException is.
   */
  static boolean temporary(IOException e) {
    if (e instanceof PhotosApi.ApiException a)
      return !a.signIn && (a.httpStatus == 408 || a.httpStatus == 429 || a.httpStatus >= 500);
    if (e instanceof SocketTimeoutException) return true;
    return !(e instanceof InterruptedIOException
        || e instanceof UserFacingException
        || e instanceof ScanFailure
        || e instanceof ReclaimEngine.Later);
  }

  /** 5 s, doubling to 5 minutes; at least a minute when Google asks to slow down. */
  static long backoff(int failures, IOException e) {
    long wait = Math.min(300_000L, 5_000L << Math.min(failures - 1, 10));
    return e instanceof PhotosApi.ApiException a && a.httpStatus == 429
        ? Math.max(60_000L, wait)
        : wait;
  }

  Result run(long deadline) throws IOException {
    int done = 0, failures = 0;
    boolean moved = false;
    long wait = 5000;
    IOException cause = null;
    Map<String, Integer> itemFailures = new HashMap<>();
    Set<String> aside = new HashSet<>();
    while (clock.now() < deadline) {
      List<ReclaimEngine.Job> pending = queue.pending();
      hooks.progress(done, done + pending.size());
      // At most one item may be between "original removed" and "replacement confirmed": a
      // charged replacement must stop the run before any other original is touched.
      boolean inFlight = false;
      for (ReclaimEngine.Job j : pending) if (j.state.remoteChanged()) inFlight = true;
      pending.removeIf(j -> !j.state.remoteChanged() && aside.contains(j.key));
      if (pending.isEmpty()) break;
      // One that just failed waits behind the others, so a few bad items can't hold up the rest.
      pending.sort(
          Comparator.comparingInt(
              j -> j.state.remoteChanged() ? -1 : itemFailures.getOrDefault(j.key, 0)));
      boolean progressed = false, waiting = false;
      IOException error = null;
      for (ReclaimEngine.Job job : pending) {
        hooks.check();
        if (clock.now() >= deadline) break;
        if (inFlight && !job.state.remoteChanged()) continue;
        ReclaimEngine.State before = job.state;
        try {
          engine.run(job, deadline);
        } catch (ReclaimEngine.Later e) {
          waiting = true;
          hooks.waiting(job, e.getMessage());
        } catch (IOException e) {
          if (!temporary(e)) throw e;
          error = e;
        }
        if (job.state != before) {
          progressed = moved = true;
          failures = 0;
          if (aside.isEmpty()) cause = null;
        }
        if (job.state == ReclaimEngine.State.CHARGED
            || job.state == ReclaimEngine.State.ATTENTION) {
          // Something unexpected happened after a deletion: don't touch more originals.
          queue.cancelQueued();
          return new Result(
              job.state == ReclaimEngine.State.CHARGED ? End.CHARGED : End.ATTENTION,
              job,
              null,
              moved);
        }
        if (error != null) {
          cause = error;
          if (!job.state.remoteChanged()
              && itemFailures.merge(job.key, 1, Integer::sum) >= MAX_ITEM_FAILURES)
            aside.add(job.key);
          break;
        }
        // This item may have stopped halfway (Google needs a moment): nothing new starts.
        if (job.state.remoteChanged() && !job.state.terminal()) inFlight = true;
        if (job.state.terminal()) hooks.progress(++done, done + queue.pending().size());
        hooks.after();
      }
      if (error != null) {
        if (++failures >= MAX_FAILURES) break;
        hooks.retrying(error);
        clock.sleep(backoff(failures, error));
        continue;
      }
      if (!waiting) continue;
      // Google needs a moment to forget a deleted original or report a new item's storage.
      clock.sleep(progressed ? 5000 : wait);
      wait = progressed ? 5000 : Math.min(wait * 2, 60000);
    }
    boolean finished = queue.pending().isEmpty();
    return new Result(
        finished ? End.FINISHED : End.LATER, null, finished ? null : cause, moved);
  }
}
