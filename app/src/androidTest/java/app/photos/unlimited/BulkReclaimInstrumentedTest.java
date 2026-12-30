package app.photos.unlimited;

import static org.junit.Assert.*;

import android.app.job.JobScheduler;
import android.content.*;
import android.graphics.*;
import android.os.ParcelFileDescriptor;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Free up over a long queue with the real run, database, staging folder, library sync and Android
 * job, against an in-memory Google. Replaces the saved account: never run it on a signed-in device.
 */
@RunWith(AndroidJUnit4.class)
public class BulkReclaimInstrumentedTest {
  static final String ACCOUNT = "scan-fixture@example.com";
  static final String CRED =
      "Email=scan-fixture%40example.com&Token=synthetic-only&androidId=1234&service=fixture";

  static class Photo {
    String key, name;
    byte[] bytes, sha1;
    long charged, version, trash;
    boolean gone, replacement;
  }

  static class FakeGoogle implements PhotosApi.Transport {
    final List<Photo> all = new ArrayList<>();
    final Map<String, byte[]> uploads = new HashMap<>();
    final Map<Integer, IOException> faults = new HashMap<>();
    final Map<String, Integer> counts = new TreeMap<>();
    long version = 1;
    int calls, latency;
    long replacementCharge;

    static String b64(byte[] b) {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    Photo add(String name, byte[] bytes, long charged) {
      Photo p = new Photo();
      p.key = "KEY" + UUID.randomUUID().toString().replace("-", "");
      p.name = name;
      p.bytes = bytes;
      p.sha1 = PhotosApi.sha1().digest(bytes);
      p.charged = charged;
      p.version = ++version;
      all.add(p);
      return p;
    }

    Photo byHash(byte[] h) {
      for (Photo p : all) if (!p.gone && Arrays.equals(p.sha1, h)) return p;
      return null;
    }

    static Proto item(Photo p) {
      Proto d =
          new Proto()
              .text(4, p.name)
              .number(7, 1700000000000L)
              .number(10, p.bytes.length)
              .message(13, new Proto().bytes(1, p.sha1));
      if (p.trash > 0) d.message(16, new Proto().number(3, p.trash));
      d.message(21, new Proto().text(1, b64(p.sha1)))
          .message(30, new Proto().number(1, 1))
          .message(35, new Proto().number(2, p.charged).number(3, 2));
      return new Proto().text(1, p.key).message(2, d).message(5, new Proto().number(1, 1));
    }

    synchronized void tick(String what) throws IOException {
      calls++;
      counts.merge(what, 1, Integer::sum);
      if (latency > 0)
        try {
          Thread.sleep(latency);
        } catch (InterruptedException e) {
          throw new InterruptedIOException();
        }
      IOException f = faults.remove(calls);
      if (f != null) throw f;
    }

    static PhotosApi.Response ok(byte[] b) {
      return new PhotosApi.Response(b, Map.of());
    }

    public synchronized PhotosApi.Response call(
        String url, String method, Map<String, String> headers, PhotosApi.Body body, long length,
        AtomicBoolean stop) throws IOException {
      if (url.equals(PhotosApi.AUTH))
        return ok("Auth=synthetic\nExpiry=9999999999\n".getBytes(StandardCharsets.UTF_8));
      ByteArrayOutputStream sent = new ByteArrayOutputStream();
      body.write(sent);
      byte[] q = sent.toByteArray();
      if (url.endsWith("/18047484249733410717")) {
        tick("library");
        String sync = new String(Proto.message(Proto.message(q, 1), 6), StandardCharsets.UTF_8);
        long since = sync.isEmpty() ? 0 : Long.parseLong(sync.substring(1));
        Proto root = new Proto();
        for (Photo p : all) {
          if (p.version <= since) continue;
          if (p.gone)
            root.message(9, new Proto().message(1,
                new Proto().number(1, 1).message(2, new Proto().text(1, p.key))));
          else root.message(2, item(p));
        }
        root.text(6, "v" + version);
        return ok(new Proto().message(1, root).build());
      }
      if (url.endsWith("/5084965799730810217")) {
        tick("find");
        Photo p = byHash(Proto.message(Proto.message(Proto.message(q, 1), 1), 1));
        if (p == null) return ok(new byte[0]);
        return ok(new Proto().message(1, new Proto().message(2, new Proto().message(2,
            new Proto().text(1, p.key)))).build());
      }
      if (url.equals(PhotosApi.DOWNLOAD)) {
        tick("prepare");
        String key = Proto.path(q, 1, 1, 1);
        return ok(new Proto().message(1, new Proto().message(5, new Proto().message(2,
            new Proto().text(6, "https://lh3.googleusercontent.com/" + key)))).build());
      }
      if (url.equals(PhotosApi.MUTATE)) {
        tick("mutate");
        long action = Proto.integer(q, 2);
        for (byte[] d : Proto.fields(q, 3))
          for (Photo p : all)
            if (!p.gone && b64(p.sha1).equals(new String(d, StandardCharsets.UTF_8))) {
              p.version = ++version;
              if (action == 1) p.trash = 1700000000L;
              else if (action == 3) p.trash = 0;
              else p.gone = true;
            }
        return ok(new byte[0]);
      }
      if (url.equals(PhotosApi.UPLOAD)) {
        tick("upload-open");
        return new PhotosApi.Response(new byte[0], Map.of("x-guploader-uploadid", "u" + calls));
      }
      if (url.startsWith(PhotosApi.UPLOAD + "?")) {
        tick("upload-put");
        uploads.put(ReclaimEngine.hex(PhotosApi.sha1().digest(q)), q);
        return ok(new Proto().text(2, "receipt").build());
      }
      if (url.endsWith("/16538846908252377752")) {
        tick("commit");
        byte[] it = Proto.message(q, 1);
        byte[] bytes = uploads.remove(ReclaimEngine.hex(Proto.message(it, 3)));
        Photo p = add(LibraryProtocol.text(it, 2), bytes, replacementCharge);
        p.replacement = true;
        return ok(new Proto().message(1, new Proto().message(3, new Proto().text(1, p.key))).build());
      }
      throw new IOException("fake: unexpected " + url);
    }

    public void stream(String url, Map<String, String> h, OutputStream sink, AtomicBoolean stop)
        throws IOException {
      tick("download");
      String key = url.substring(url.lastIndexOf('/') + 1);
      for (Photo p : all) if (p.key.equals(key)) sink.write(p.bytes);
    }
  }

  static byte[] mock(int seed) {
    Random r = new Random(seed);
    Bitmap b = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
    Canvas c = new Canvas(b);
    c.drawColor(0xff000000 | r.nextInt(0xffffff));
    Paint p = new Paint();
    for (int i = 0; i < 200; i++) {
      p.setColor(0xff000000 | r.nextInt(0xffffff));
      c.drawCircle(r.nextInt(640), r.nextInt(480), 5 + r.nextInt(60), p);
    }
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    b.compress(Bitmap.CompressFormat.JPEG, 90, o);
    b.recycle();
    return o.toByteArray();
  }

  final Context context = ApplicationProvider.getApplicationContext();
  final Settings settings = new Settings(context);
  final FakeGoogle google = new FakeGoogle();
  final AtomicBoolean stop = new AtomicBoolean();
  InventoryDb db;
  ReclaimDb jobs;

  @Before
  public void setUp() throws Exception {
    shell("pm grant " + context.getPackageName() + " android.permission.POST_NOTIFICATIONS");
    ReclaimJob.cancel(context);
    for (int i = 0; i < 100 && ReclaimRun.busy(); i++) Thread.sleep(100);
    assertFalse(ReclaimRun.busy());
    new AccountStore(context).save(CRED);
    db = new InventoryDb(context);
    jobs = new ReclaimDb(context);
    jobs.getWritableDatabase().delete("jobs", null, null);
    db.reset(ACCOUNT);
    settings.reclaimNote("");
    settings.reclaimIdleRuns(0);
    settings.reclaimAuto(ACCOUNT); // what tapping Free up does
    ReclaimService.ensureChannel(context);
    ReclaimRun.testTransport = google;
  }

  @After
  public void tearDown() throws Exception {
    ReclaimRun.pause(context);
    for (int i = 0; i < 100 && ReclaimRun.busy(); i++) Thread.sleep(100);
    ReclaimRun.testTransport = null;
    jobs.getWritableDatabase().delete("jobs", null, null);
    db.reset(ACCOUNT);
    jobs.close();
    db.close();
    new AccountStore(context).clear();
  }

  static String shell(String command) throws IOException {
    try (InputStream in =
        new ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation()
                .getUiAutomation()
                .executeShellCommand(command))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  void queue(int n) throws Exception {
    for (int i = 0; i < n; i++) {
      byte[] bytes = mock(i);
      google.add(String.format(Locale.ROOT, "MOCK_%04d.jpg", i), bytes, bytes.length);
    }
    LibrarySync.run(context, db, new PhotosApi(CRED, google, stop), new AccountStore(context),
        ACCOUNT, stop, 50, System.currentTimeMillis() + 60000, null);
    for (Photo p : new ArrayList<>(google.all))
      assertTrue(jobs.enqueue(ReclaimEngine.Job.of(ACCOUNT, db.item(ACCOUNT, p.key))));
    google.calls = 0;
  }

  void run(long limit) {
    assertTrue(ReclaimRun.run(context, stop, limit, false, () -> {}));
  }

  int count(ReclaimEngine.State state) {
    int n = 0;
    for (ReclaimEngine.Job j : jobs.recent(ACCOUNT, 100000)) if (j.state == state) n++;
    return n;
  }

  boolean continuationScheduled() {
    return context.getSystemService(JobScheduler.class).getPendingJob(ReclaimJob.ID) != null;
  }

  /** Each original is gone, and exactly one free copy with the same bytes replaced it. */
  void assertAllReplaced(int n) {
    assertEquals(n, count(ReclaimEngine.State.DONE));
    Map<String, Integer> copies = new HashMap<>();
    for (Photo p : google.all) {
      assertTrue(p.name, p.replacement != p.gone);
      if (p.replacement) copies.merge(ReclaimEngine.hex(p.sha1), 1, Integer::sum);
    }
    assertEquals(n, copies.size());
    for (int c : copies.values()) assertEquals(1, c);
    assertEquals("", settings.reclaimNote());
    assertFalse(continuationScheduled());
    assertEquals(0, jobs.unsafeAll());
  }

  @Test
  public void longQueueSurvivesFailuresAlongTheWay() throws Exception {
    queue(200);
    for (int call = 130; call < 2000; call += 260)
      google.faults.put(
          call,
          call % 520 == 130
              ? new SocketTimeoutException("timeout")
              : new PhotosApi.ApiException("HTTP 503", false, false, 503));
    int faults = google.faults.size();
    run(10 * 60_000L);
    assertTrue("no fault happened", google.faults.size() < faults - 3);
    assertAllReplaced(200);
  }

  @Test
  public void timeLimitContinuesInTheBackground() throws Exception {
    queue(60);
    google.latency = 10;
    run(4000);
    int first = count(ReclaimEngine.State.DONE);
    assertTrue("done in the first run: " + first, first > 0 && first < 60);
    // Not forced: Android itself has to start the rest, and soon.
    for (int i = 0; i < 300 && !ReclaimRun.busy(); i++) Thread.sleep(100);
    assertTrue("Android didn't start the continuation", ReclaimRun.busy());
    for (int i = 0; i < 900 && count(ReclaimEngine.State.DONE) < 60; i++) Thread.sleep(100);
    for (int i = 0; i < 900 && ReclaimRun.busy(); i++) Thread.sleep(100);
    assertAllReplaced(60);
  }

  @Test
  public void openingTheAppResumesAnInterruptedRun() throws Exception {
    queue(5);
    context.startActivity(
        new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    for (int i = 0; i < 300 && count(ReclaimEngine.State.DONE) < 5; i++) Thread.sleep(100);
    for (int i = 0; i < 900 && ReclaimRun.busy(); i++) Thread.sleep(100);
    assertAllReplaced(5);
  }

  @Test
  public void pauseStopsAndDoesNotContinueByItself() throws Exception {
    queue(60);
    google.latency = 20;
    Thread run = new Thread(() -> run(60_000));
    run.start();
    for (int i = 0; i < 300 && count(ReclaimEngine.State.DONE) < 3; i++) Thread.sleep(50);
    ReclaimRun.pause(context);
    run.join(30_000);
    assertFalse(run.isAlive());
    int done = count(ReclaimEngine.State.DONE);
    assertTrue("done: " + done, done >= 3 && done < 60);
    assertFalse(continuationScheduled());
    assertEquals(context.getString(R.string.reclaim_paused), settings.reclaimNote());
    stop.set(false);
    settings.reclaimAuto(ACCOUNT);
    google.latency = 0;
    run(60_000);
    assertAllReplaced(60);
  }

  @Test
  public void anotherAccountNeverInheritsTheContinuation() throws Exception {
    queue(5);
    settings.reclaimAuto("someone-else@example.com");
    ReclaimJob.schedule(context, 0);
    shell("cmd jobscheduler run -f " + context.getPackageName() + " " + ReclaimJob.ID);
    Thread.sleep(3000);
    assertEquals(5, count(ReclaimEngine.State.QUEUED));
    assertEquals(0, google.calls);
  }

  @Test
  public void aReplacementThatUsesStorageStopsTheRest() throws Exception {
    queue(20);
    google.replacementCharge = 1000;
    run(60_000);
    assertEquals(1, count(ReclaimEngine.State.CHARGED));
    assertFalse(continuationScheduled());
    assertEquals(context.getString(R.string.reclaim_stopped_charged), settings.reclaimNote());
    int touched = 0;
    for (Photo p : google.all) if (!p.replacement && (p.gone || p.trash > 0)) touched++;
    assertEquals(1, touched);
  }
}
