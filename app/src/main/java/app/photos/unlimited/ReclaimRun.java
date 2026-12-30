package app.photos.unlimited;

import android.app.NotificationManager;
import android.content.Context;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One pass over the queued reclaim jobs, shared by ReclaimService (started by the user) and
 * ReclaimJob (continues what was interrupted). Only one pass runs at a time. The whole run stops
 * as soon as one replacement is charged: the remaining originals then stay untouched.
 */
final class ReclaimRun {
  private static final AtomicBoolean BUSY = new AtomicBoolean();
  private static volatile String status = "";
  private static volatile String progress = "";
  private static volatile AtomicBoolean current;

  /** Set only by instrumentation tests, to run against an in-memory Google. */
  static volatile PhotosApi.Transport testTransport;

  private ReclaimRun() {}

  static boolean busy() {
    return BUSY.get();
  }

  static String status() {
    return progress.isEmpty() ? status : progress + "\n" + status;
  }

  /** The user's pause: stops whichever run is active and keeps it from continuing by itself. */
  static void pause(Context context) {
    new Settings(context).reclaimAuto("");
    ReclaimJob.cancel(context);
    AtomicBoolean stop = current;
    if (stop != null) stop.set(true);
  }

  /** Finishes staged copies left by an earlier install; see ReclaimRecovery. */
  private static void recover(
      Context context, PhotosApi api, String account, AtomicBoolean stop) throws IOException {
    ReclaimRecovery.index(context);
    java.util.Set<String> pendingConsent = new Settings(context).recoveryCleanup();
    List<ReclaimRecovery.Orphan> orphans = new java.util.ArrayList<>();
    // Already verified and in Google Photos; only waiting for the user's delete consent.
    for (ReclaimRecovery.Orphan o : ReclaimRecovery.orphans(context))
      if (!pendingConsent.contains(o.uri().toString())) orphans.add(o);
    if (orphans.isEmpty()) return;
    say(
        context,
        context.getResources()
            .getQuantityString(R.plurals.reclaim_finishing_leftovers, orphans.size(), orphans.size()));
    Settings settings = new Settings(context);
    ReclaimRecovery.Result r =
        ReclaimRecovery.finish(context, api, account, orphans, settings.recoveryApproved(), stop);
    java.util.Set<String> cleanup = settings.recoveryCleanup();
    for (android.net.Uri uri : r.consent()) cleanup.add(uri.toString());
    settings.recoveryCleanup(cleanup);
    settings.recoveryOtherAccount(r.otherAccount());
  }

  private static void guard(ReclaimDb db, ReclaimEngine engine, String account, long minAge) {
    for (ReclaimEngine.Job job : db.guarding(account)) {
      if (System.currentTimeMillis() - job.updated < minAge) continue;
      try {
        engine.guard(job);
      } catch (IOException e) {
        // Kept for the next run: the app's copy is only removed after a successful check.
      }
    }
  }

  private static void say(Context context, String text) {
    status = text;
    show(context, text, 0, 0);
  }

  private static void show(Context context, String text, long done, long total) {
    String line = progress.isEmpty() ? text : progress + " · " + text;
    context
        .getSystemService(NotificationManager.class)
        .notify(
            ReclaimService.NOTIFICATION, ReclaimService.notification(context, line, done, total));
  }

  /** Sleeps in short slices, so a pause never waits for a long retry delay. */
  private static ReclaimEngine.Clock clock(AtomicBoolean stop) {
    return new ReclaimEngine.Clock() {
      public long now() {
        return System.currentTimeMillis();
      }

      public void sleep(long millis) throws InterruptedIOException {
        long end = now() + millis;
        for (long left = millis; left > 0; left = end - now()) {
          PhotosApi.checkStopped(stop);
          ReclaimEngine.SYSTEM.sleep(Math.min(left, 500));
        }
        PhotosApi.checkStopped(stop);
      }
    };
  }

  /** "The network failed" in the user's language instead of a Java exception name. */
  private static String reason(IOException e) {
    String text =
        ReclaimLoop.temporary(e) && !(e instanceof UserFacingException)
            ? Text.get(R.string.reclaim_reason_network)
            : Text.reason(e);
    return text.replaceAll("[.。]$", ""); // it goes inside a sentence
  }

  /**
   * Works until everything is done, the user pauses, or {@code limit} milliseconds pass. Returns
   * false when another run holds the queue. {@code alive} is called before every item. {@code
   * inJob}: called from ReclaimJob, which Android itself restarts and which rescheduling would stop.
   */
  static boolean run(
      Context context, AtomicBoolean stop, long limit, boolean inJob, Runnable alive) {
    if (!BUSY.compareAndSet(false, true)) return false;
    current = stop;
    progress = "";
    Settings settings = new Settings(context);
    AccountStore store = new AccountStore(context);
    String account = store.email();
    ReclaimEngine.Clock clock = clock(stop);
    long deadline = clock.now() + limit;
    boolean[] moved = {false};
    boolean resume = false;
    String note = "";
    alive.run();
    // If the system kills the app mid-run, this brings the run back.
    if (ReclaimJob.mayContinue(context) && !inJob) ReclaimJob.schedule(context, ReclaimJob.SAFETY_NET);
    try (ReclaimDb db = new ReclaimDb(context)) {
      note = Text.get(R.string.reclaim_reconnect);
      if (account.isEmpty()) return true;
      String credential = store.load();
      // Never act for one account with another account's credential.
      if (!PhotosApi.email(credential).equalsIgnoreCase(account)) return true;
      note = "";
      PhotosApi.Transport fake = testTransport;
      PhotosApi api =
          fake == null
              ? new PhotosApi(credential, stop)
              : new PhotosApi(credential, fake, stop);
      long[] lastNotice = {0};
      ReclaimEngine engine =
          new ReclaimEngine(
              new ReclaimRemote(context, api, account, stop),
              job -> {
                ReclaimEngine.Job old = db.job(job.account, job.key);
                if (old != null && old.state != job.state) moved[0] = true;
                db.save(job);
              },
              new ReclaimEngine.Events() {
                public void step(ReclaimEngine.Job job, String detail) {
                  say(context, job.name + ": " + detail);
                }

                public void bytes(ReclaimEngine.Job job, long done, long total) {
                  long now = System.currentTimeMillis();
                  if (now - lastNotice[0] < 1000) return;
                  lastNotice[0] = now;
                  show(context, job.name, done, total);
                }
              },
              ReclaimService.dir(context),
              ReclaimEngine.SYSTEM);
      recover(context, api, account, stop);
      guard(db, engine, account, ReclaimService.GUARD_DELAY);
      ReclaimLoop.Result result =
          new ReclaimLoop(
                  engine,
                  new ReclaimLoop.Queue() {
                    public List<ReclaimEngine.Job> pending() {
                      return db.pending(account);
                    }

                    public void cancelQueued() {
                      db.cancelQueued(account);
                    }
                  },
                  new ReclaimLoop.Hooks() {
                    public void check() throws IOException {
                      PhotosApi.checkStopped(stop);
                      if (!account.equals(store.email())) throw new InterruptedIOException();
                      alive.run();
                    }

                    public void progress(int done, int total) {
                      if (total > 0)
                        progress = Text.get(R.string.reclaim_progress, done, total);
                    }

                    public void waiting(ReclaimEngine.Job job, String message) {
                      say(context, job.name + ": " + message);
                    }

                    public void retrying(IOException cause) {
                      say(context, Text.get(R.string.reclaim_retrying, reason(cause)));
                    }

                    public void after() {
                      guard(db, engine, account, ReclaimService.GUARD_DELAY);
                    }
                  },
                  clock)
              .run(deadline);
      if (result.end() == ReclaimLoop.End.CHARGED)
        note = Text.get(R.string.reclaim_stopped_charged);
      else if (result.end() == ReclaimLoop.End.ATTENTION)
        note = Text.get(R.string.reclaim_stopped_attention, result.job().name);
      // Give Google Photos time to react to the deletions, then check every phone file.
      long last = 0;
      for (ReclaimEngine.Job job : db.guarding(account)) last = Math.max(last, job.updated);
      if (last > 0) {
        say(context, Text.get(R.string.reclaim_checking_phone));
        long wait = last + ReclaimService.GUARD_DELAY - clock.now();
        if (wait > 0) clock.sleep(Math.min(wait, ReclaimService.GUARD_DELAY));
        guard(db, engine, account, 0);
      }
      switch (result.end()) {
        case CHARGED, ATTENTION -> {} // the note above is what matters
        case FINISHED -> {
          // Items may have been added while the phone files were checked.
          if (db.pending(account).isEmpty()) say(context, Text.get(R.string.reclaim_finished));
          else {
            resume = true;
            note = Text.get(R.string.reclaim_continues);
          }
        }
        case LATER -> {
          resume = true;
          note =
              result.cause() == null
                  ? Text.get(R.string.reclaim_continues)
                  : Text.get(R.string.reclaim_continues_after, reason(result.cause()));
        }
      }
    } catch (InterruptedIOException e) {
      // A pause turned reclaimAuto off; otherwise Android ended the run and it continues later.
      resume = ReclaimJob.mayContinue(context);
      // Interrupted after a charged item: that reason stays.
      if (note.isEmpty())
        note = Text.get(resume ? R.string.reclaim_continues : R.string.reclaim_paused);
      else resume = false;
    } catch (IOException e) {
      // Waiting doesn't fix a refusal (HTTP 403, for example): the user has to act.
      resume = !(e instanceof PhotosApi.ApiException) || ReclaimLoop.temporary(e);
      note =
          resume
              ? Text.get(R.string.reclaim_continues_after, reason(e))
              : ((PhotosApi.ApiException) e).signIn
                  ? Text.get(R.string.reclaim_reconnect)
                  : Text.get(R.string.reclaim_interrupted, Text.reason(e));
    } catch (Exception e) {
      note = Text.get(R.string.reclaim_unexpected);
    } finally {
      if (!note.isEmpty()) status = note;
      progress = "";
      settings.reclaimNote(note);
      boolean next = resume && ReclaimJob.mayContinue(context);
      if (!next) {
        settings.reclaimAuto("");
        ReclaimJob.cancel(context);
      }
      ReclaimService.warnIfOnlyOnPhone(context, account);
      current = null;
      BUSY.set(false);
      // Last: the next run may start at once, and must not find this one still busy.
      if (next) ReclaimJob.scheduleNext(context, moved[0]);
    }
    return true;
  }
}
