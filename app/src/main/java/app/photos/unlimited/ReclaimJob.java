package app.photos.unlimited;

import android.app.NotificationManager;
import android.app.job.*;
import android.content.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Continues a Free up run that the user started and that something other than the user stopped.
 * Android gives a background job about 10 minutes, so a long queue takes several jobs.
 */
public final class ReclaimJob extends JobService {
  static final int ID = 7404;
  static final long SAFETY_NET = 30 * 60_000L;

  /** Ends between two steps, before Android's own limit cuts one short. */
  private static final long RUN_LIMIT = 8 * 60_000L;

  /** Runs in a row that moved nothing before the app waits for the user instead. */
  static final int MAX_IDLE_RUNS = 6;

  private AtomicBoolean stop;

  static void schedule(Context c, long delay) {
    c.getSystemService(JobScheduler.class)
        .schedule(job(c).setRequiresBatteryNotLow(true).setMinimumLatency(delay).build());
  }

  /**
   * Android may hold an ordinary job back for half an hour after it is due. Asks for an expedited
   * one, of which it allows a limited time a day, and falls back to an ordinary one.
   */
  private static void scheduleNow(Context c) {
    if (c.getSystemService(JobScheduler.class).schedule(job(c).setExpedited(true).build())
        != JobScheduler.RESULT_SUCCESS) schedule(c, 60_000);
  }

  private static JobInfo.Builder job(Context c) {
    return new JobInfo.Builder(ID, new ComponentName(c, ReclaimJob.class))
        .setRequiredNetworkType(
            new Settings(c).wifi() ? JobInfo.NETWORK_TYPE_UNMETERED : JobInfo.NETWORK_TYPE_ANY)
        .setPersisted(true);
  }

  /** At once after a run that got somewhere; otherwise 15 minutes, doubling. */
  static void scheduleNext(Context c, boolean moved) {
    Settings settings = new Settings(c);
    int idle = moved ? 0 : settings.reclaimIdleRuns() + 1;
    settings.reclaimIdleRuns(idle);
    if (idle >= MAX_IDLE_RUNS) {
      settings.reclaimAuto("");
      settings.reclaimNote(Text.get(R.string.reclaim_gave_up));
      cancel(c);
      return;
    }
    if (idle == 0) scheduleNow(c);
    else schedule(c, 15 * 60_000L << (idle - 1));
  }

  /** The user started Free up for the account that is still connected, and hasn't paused it. */
  static boolean mayContinue(Context c) {
    String account = new Settings(c).reclaimAuto();
    return !account.isEmpty() && account.equals(new AccountStore(c).email());
  }

  static void cancel(Context c) {
    c.getSystemService(JobScheduler.class).cancel(ID);
  }

  @Override
  public boolean onStartJob(JobParameters parameters) {
    if (!mayContinue(this)) return false;
    if (InventoryService.busy()) {
      schedule(this, 5 * 60_000L); // a storage scan holds the library
      return false;
    }
    ReclaimService.ensureChannel(this);
    AtomicBoolean mine = stop = new AtomicBoolean();
    new Thread(
            () -> {
              boolean ran = ReclaimRun.run(this, mine, RUN_LIMIT, true, () -> {});
              if (ran)
                getSystemService(NotificationManager.class).cancel(ReclaimService.NOTIFICATION);
              // Another run is active: stay as its safety net.
              else schedule(this, SAFETY_NET);
              jobFinished(parameters, false);
            },
            "photos-reclaim-job")
        .start();
    return true;
  }

  @Override
  public boolean onStopJob(JobParameters parameters) {
    if (stop != null) stop.set(true);
    // Normally the run schedules its own continuation as it ends; this covers a killed process.
    return mayContinue(this);
  }
}
