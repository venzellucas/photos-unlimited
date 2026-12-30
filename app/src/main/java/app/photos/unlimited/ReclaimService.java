package app.photos.unlimited;

import android.app.*;
import android.content.*;
import android.os.IBinder;
import android.os.PowerManager;
import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs {@link ReclaimRun} in a visible foreground service, started by the user. */
public final class ReclaimService extends Service {
  static final int NOTIFICATION = 7402;

  /** Android 15 stops dataSync services after 6 hours a day; end first, between two items. */
  static final long RUN_LIMIT = 5 * 60 * 60 * 1000L;

  private final AtomicBoolean stop = new AtomicBoolean();
  private PowerManager.WakeLock wake;
  private volatile boolean ownsRun;
  private volatile boolean automatic;

  public static boolean busy() {
    return ReclaimRun.busy();
  }

  public static String status() {
    return ReclaimRun.status();
  }

  /** Where staged copies live, as MediaStore records it. */
  public static final String STAGING_PATH = "Pictures/Photos Unlimited/Pending upload/";

  /**
   * Staged copies live in shared storage, not private app storage: they survive uninstalling the
   * app or clearing its data, and a new install can finish them (see ReclaimRecovery).
   */
  public static File dir(Context context) {
    return new File(
        android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_PICTURES),
        "Photos Unlimited/Pending upload");
  }

  @Override
  public void onCreate() {
    super.onCreate();
    ensureChannel(this);
  }

  /** Creating a channel that already exists only updates its name (to the current language). */
  static void ensureChannel(Context context) {
    context
        .getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(
                "reclaim",
                context.getString(R.string.channel_reclaim),
                NotificationManager.IMPORTANCE_LOW));
  }

  static Notification notification(Context context, String text, long done, long total) {
    PendingIntent open =
        PendingIntent.getActivity(
            context,
            6,
            new Intent(context, MainActivity.class).putExtra("screen", 3),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    PendingIntent pause =
        PendingIntent.getService(
            context,
            7,
            new Intent(context, ReclaimService.class).setAction("pause"),
            PendingIntent.FLAG_IMMUTABLE);
    Notification.Builder b =
        new Notification.Builder(context, "reclaim")
            .setSmallIcon(R.drawable.ic_storage)
            .setContentTitle(context.getString(R.string.reclaim_notification_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, context.getString(R.string.action_pause), pause).build());
    if (total > 0) b.setProgress(1000, (int) (done * 1000 / total), false);
    else b.setProgress(0, 0, true);
    return b.build();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && "pause".equals(intent.getAction())) {
      ReclaimRun.pause(this);
      if (!ownsRun) stopSelf(startId); // the run belongs to ReclaimJob
      return START_NOT_STICKY;
    }
    startForeground(
        NOTIFICATION, notification(this, getString(R.string.reclaim_preparing), 0, 0));
    if (ownsRun) return START_NOT_STICKY;
    ownsRun = true;
    automatic = intent != null && intent.getBooleanExtra("automatic", false);
    // The user asked for this: from now on it may also continue in the background.
    Settings settings = new Settings(this);
    settings.reclaimIdleRuns(0);
    settings.reclaimAuto(new AccountStore(this).email());
    wake =
        getSystemService(PowerManager.class)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotosUnlimited:reclaim");
    wake.setReferenceCounted(false);
    new Thread(this::work, "photos-reclaim").start();
    return START_NOT_STICKY;
  }

  private void beforeItem() {
    wake.acquire(30 * 60 * 1000L);
    // Nobody tapped anything for this run: leaving Wi-Fi hands it to ReclaimJob, which waits.
    if (automatic
        && new Settings(this).wifi()
        && getSystemService(android.net.ConnectivityManager.class).isActiveNetworkMetered())
      stop.set(true);
  }

  private void work() {
    try {
      // If a background run is active this returns at once, and that run picks up new items.
      ReclaimRun.run(this, stop, RUN_LIMIT, false, this::beforeItem);
    } finally {
      ownsRun = false;
      if (wake.isHeld()) wake.release();
      stopForeground(STOP_FOREGROUND_REMOVE);
      stopSelf();
    }
  }

  /**
   * Android gives apps no warning before they are uninstalled, and uninstalling removes nothing
   * from the staging folder. Still, while an original exists only on this phone, say so plainly.
   * Also runs at boot, after an app update and when the app opens, because a swiped-away or
   * rebooted notification would otherwise stay gone. {@code account} is unused (every account
   * counts); new callers pass "". Returns the count of items only on this phone. Synchronized so a
   * read-then-post from one caller can't land after another caller's newer cancel.
   */
  static synchronized int warnIfOnlyOnPhone(Context context, String account) {
    ensureChannel(context); // a boot-time post must work even if Free up never ran in this install
    NotificationManager nm = context.getSystemService(NotificationManager.class);
    int unsafe;
    try (ReclaimDb db = new ReclaimDb(context)) {
      unsafe = db.unsafeAll(); // every account: switching accounts must not hide this
    }
    if (unsafe == 0) {
      nm.cancel(7403);
      return 0;
    }
    PendingIntent open =
        PendingIntent.getActivity(
            context,
            8,
            new Intent(context, MainActivity.class).putExtra("screen", 3),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    String text =
        context.getResources().getQuantityString(R.plurals.reclaim_only_on_phone, unsafe, unsafe);
    nm.notify(
        7403,
        new Notification.Builder(context, "reclaim")
            .setSmallIcon(R.drawable.ic_storage)
            .setContentTitle(context.getString(R.string.reclaim_dont_uninstall))
            .setContentText(text)
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .build());
    return unsafe;
  }

  /** Google Photos removed phone copies about 3 s after a cloud deletion in testing. */
  static final long GUARD_DELAY = 60_000;

  @Override
  public void onDestroy() {
    stop.set(true);
    if (!ownsRun && wake != null && wake.isHeld()) wake.release();
    super.onDestroy();
  }

  @Override
  public void onTimeout(int startId, int type) {
    stop.set(true);
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
