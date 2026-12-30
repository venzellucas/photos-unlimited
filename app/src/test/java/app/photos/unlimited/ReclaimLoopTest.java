package app.photos.unlimited;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.util.*;
import org.junit.Before;
import org.junit.Test;

/** The whole queue against an in-memory Google that fails at chosen calls. */
public class ReclaimLoopTest {
  /** Fails the n-th call with an error, before or after the call took effect. */
  record Fault(IOException error, boolean after) {}

  class Google implements ReclaimEngine.Remote {
    final Map<String, LibraryProtocol.Item> library = new HashMap<>();
    final Map<String, byte[]> bytes = new HashMap<>();
    final Map<Integer, Fault> faults = new HashMap<>();
    final Map<String, Integer> uploads = new HashMap<>();
    final Set<String> brokenDownloads = new HashSet<>();
    IOException always;
    int calls, lookupLag, maxInFlight;
    long charge;
    Runnable onCall = () -> {};

    interface Step<T> {
      T run() throws IOException;
    }

    <T> T call(Step<T> step) throws IOException {
      onCall.run();
      if (always != null) throw always;
      Fault f = faults.remove(++calls);
      if (f != null && !f.after) throw f.error;
      T result = step.run();
      if (f != null) throw f.error;
      return result;
    }

    void put(String key, String name, byte[] data, long charged, boolean trash) {
      byte[] h = PhotosApi.sha1().digest(data);
      bytes.put(key, data);
      library.put(key, item(key, name, data.length, charged, trash, h));
    }

    public String find(byte[] h) throws IOException {
      return call(
          () -> {
            for (var i : library.values()) if (Arrays.equals(i.extra().sha1(), h)) return i.key();
            return "";
          });
    }

    public List<PhotosApi.Link> downloadLinks(String key) throws IOException {
      return call(() -> List.of(new PhotosApi.Link("1", "https://x.googleusercontent.com/" + key)));
    }

    public byte[] download(String url, File target, long limit, PhotosApi.Progress p)
        throws IOException {
      return call(
          () -> {
            String key = url.substring(url.lastIndexOf('/') + 1);
            if (brokenDownloads.contains(key)) throw http(503);
            Files.write(target.toPath(), bytes.get(key));
            return PhotosApi.sha1().digest(bytes.get(key));
          });
    }

    String byDedup(String dedup) {
      for (var i : library.values()) if (i.extra().dedup().equals(dedup)) return i.key();
      return null;
    }

    public void trash(String dedup) throws IOException {
      call(
          () -> {
            var i = library.get(byDedup(dedup));
            library.put(
                i.key(), item(i.key(), i.name(), i.size(), i.charged(), true, i.extra().sha1()));
            return null;
          });
      int n = 0;
      for (var j : jobs) if (j.state.remoteChanged() && !j.state.terminal()) n++;
      maxInFlight = Math.max(maxInFlight, n);
    }

    public void delete(String dedup) throws IOException {
      call(
          () -> {
            String key = byDedup(dedup);
            if (key != null) library.remove(key);
            return null;
          });
    }

    public String upload(ReclaimEngine.Job job, File file, PhotosApi.Progress p)
        throws IOException {
      return call(
          () -> {
            uploads.merge(job.name, 1, Integer::sum);
            put("new-" + job.name, job.name, Files.readAllBytes(file.toPath()), charge, false);
            return "new-" + job.name;
          });
    }

    int lag;

    public LibraryProtocol.Item lookup(String key) throws IOException {
      return call(
          () -> {
            if (key.startsWith("new-") && lag++ < lookupLag) return null;
            lag = 0;
            return library.get(key);
          });
    }

    public void setCaption(String d, String c) {}

    public void setFavorite(String d) {}

    public void setArchived(String d) {}

    public void restore(String d) {}
  }

  static LibraryProtocol.Item item(
      String key, String name, long size, Long charged, boolean trash, byte[] h) {
    String dedup = Base64.getUrlEncoder().withoutPadding().encodeToString(h) + "/" + key;
    return new LibraryProtocol.Item(
        key, name, 1, size, charged, 1700000000000L, trash, false, 1, extra(dedup, h));
  }

  static LibraryProtocol.Extra extra(String dedup, byte[] h) {
    return new LibraryProtocol.Extra(dedup, h, "", false, false, true, false, false);
  }

  static PhotosApi.ApiException http(int code) {
    return new PhotosApi.ApiException("HTTP " + code, false, false, code);
  }

  final Google google = new Google();
  final List<ReclaimEngine.Job> jobs = new ArrayList<>();
  final List<Long> sleeps = new ArrayList<>();
  long now = 1_000_000;
  boolean paused;
  Runnable onAfter = () -> {};
  File dir;

  @Before
  public void setUp() throws Exception {
    dir = Files.createTempDirectory("reclaim-loop").toFile();
    for (int i = 0; i < 10; i++) {
      google.put("old" + i, "p" + i + ".jpg", ("photo " + i).getBytes(), 100, false);
      ReclaimEngine.Job j = ReclaimEngine.Job.of("me", google.library.get("old" + i));
      j.updated = i;
      jobs.add(j);
    }
  }

  ReclaimLoop.Result run() throws IOException {
    return run(Long.MAX_VALUE);
  }

  ReclaimLoop.Result run(long deadline) throws IOException {
    ReclaimEngine.Clock clock =
        new ReclaimEngine.Clock() {
          public long now() {
            return now;
          }

          public void sleep(long ms) {
            sleeps.add(ms);
            now += ms;
          }
        };
    ReclaimEngine engine =
        new ReclaimEngine(google, j -> now += 100, (j, d) -> {}, dir, clock);
    return new ReclaimLoop(
            engine,
            new ReclaimLoop.Queue() {
              public List<ReclaimEngine.Job> pending() {
                List<ReclaimEngine.Job> r = new ArrayList<>(jobs);
                r.removeIf(j -> j.state.terminal());
                r.sort(Comparator.comparing(j -> !j.state.remoteChanged()));
                return r;
              }

              public void cancelQueued() {
                jobs.removeIf(j -> j.state == ReclaimEngine.State.QUEUED);
              }
            },
            new ReclaimLoop.Hooks() {
              public void check() throws IOException {
                if (paused) throw new InterruptedIOException();
              }

              public void progress(int done, int total) {
                assertTrue(done + "/" + total, done >= 0 && done <= total);
              }

              public void waiting(ReclaimEngine.Job job, String message) {}

              public void retrying(IOException cause) {}

              public void after() {
                onAfter.run();
              }
            },
            clock)
        .run(deadline);
  }

  int count(ReclaimEngine.State s) {
    int n = 0;
    for (var j : jobs) if (j.state == s) n++;
    return n;
  }

  void assertAllDone(ReclaimLoop.Result r) {
    assertEquals(ReclaimLoop.End.FINISHED, r.end());
    assertEquals(10, count(ReclaimEngine.State.DONE));
    assertTrue("two originals were removed at once", google.maxInFlight <= 1);
    for (var e : google.uploads.entrySet()) assertEquals(e.getKey(), 1, (int) e.getValue());
  }

  /** Every single call of the first two photos fails once, before and after taking effect. */
  @Test
  public void anyOneTemporaryFailureIsSurvived() throws Exception {
    for (IOException error :
        List.of(new SocketTimeoutException("t"), http(429), http(503), new IOException("reset")))
      for (boolean after : new boolean[] {false, true})
        for (int call = 1; call <= 22; call++) {
          google.library.clear();
          google.bytes.clear();
          google.uploads.clear();
          google.calls = google.maxInFlight = 0;
          jobs.clear();
          setUp();
          google.faults.put(call, new Fault(error, after));
          assertAllDone(run());
          assertTrue("the fault never happened", google.faults.isEmpty());
        }
  }

  @Test
  public void manyFailuresInALongRunAreSurvived() throws Exception {
    for (int i = 10; i < 200; i += 10)
      google.faults.put(i, new Fault(new SocketTimeoutException("t"), i % 20 == 0));
    assertAllDone(run());
  }

  @Test
  public void slowConfirmationHoldsBackTheNextOriginal() throws Exception {
    google.lookupLag = 3;
    assertAllDone(run());
    assertEquals(1, google.maxInFlight);
  }

  @Test
  public void anOutageEndsTheRunForNowWithoutFailingPhotos() throws Exception {
    google.always = new java.net.UnknownHostException("offline");
    ReclaimLoop.Result r = run();
    assertEquals(ReclaimLoop.End.LATER, r.end());
    assertSame(google.always, r.cause());
    assertFalse(r.moved());
    assertEquals(10, count(ReclaimEngine.State.QUEUED));
    assertEquals(ReclaimLoop.MAX_FAILURES - 1, sleeps.size());
    google.always = null;
    assertAllDone(run());
  }

  @Test
  public void onePhotoGoogleCannotServeDoesNotBlockTheOthers() throws Exception {
    google.brokenDownloads.add("old0");
    ReclaimLoop.Result r = run();
    assertEquals(ReclaimLoop.End.LATER, r.end());
    assertEquals(9, count(ReclaimEngine.State.DONE));
    assertEquals(ReclaimEngine.State.QUEUED, jobs.get(0).state);
    google.brokenDownloads.clear();
    assertAllDone(run());
  }

  @Test
  public void severalBrokenPhotosAtTheFrontDoNotHoldUpTheRest() throws Exception {
    for (int i = 0; i < 5; i++) google.brokenDownloads.add("old" + i);
    assertEquals(ReclaimLoop.End.LATER, run().end());
    assertEquals(5, count(ReclaimEngine.State.DONE));
    assertEquals(5, count(ReclaimEngine.State.QUEUED));
  }

  @Test
  public void aRefusedPhotoFailsAloneAndUntouched() throws Exception {
    google.faults.put(1, new Fault(new PhotosApi.ApiException("HTTP 400", false, true, 400), false));
    assertEquals(ReclaimLoop.End.FINISHED, run().end());
    assertEquals(9, count(ReclaimEngine.State.DONE));
    assertEquals(ReclaimEngine.State.FAILED, jobs.get(0).state);
    assertFalse(google.library.get("old0").trash());
    assertTrue(sleeps.isEmpty());
  }

  @Test
  public void afterTheTimeLimitNoOtherItemIsVisited() throws Exception {
    int[] visits = {0};
    onAfter = () -> visits[0]++;
    google.onCall = () -> now += 1000;
    assertEquals(ReclaimLoop.End.LATER, run(now + 2500).end());
    assertTrue("visited " + visits[0], visits[0] <= 1);
  }

  @Test
  public void anOldFailureIsNotBlamedForTheTimeLimit() throws Exception {
    google.faults.put(2, new Fault(new SocketTimeoutException("t"), false));
    ReclaimLoop.Result r = run(now + 9000);
    assertEquals(ReclaimLoop.End.LATER, r.end());
    assertTrue(r.moved());
    assertNull(r.cause());
  }

  @Test
  public void aPauseIsNotRetried() throws Exception {
    paused = true;
    assertThrows(InterruptedIOException.class, this::run);
    assertTrue(sleeps.isEmpty());
  }

  @Test
  public void signInAndRefusalsAreNotRetried() {
    google.always = new PhotosApi.ApiException("sign in", true, false, 401);
    assertThrows(PhotosApi.ApiException.class, this::run);
    google.always = new PhotosApi.ApiException("HTTP 403", false, false, 403);
    assertThrows(PhotosApi.ApiException.class, this::run);
    assertTrue(sleeps.isEmpty());
  }

  @Test
  public void aLostSignInDuringADownloadDoesNotFailThePhoto() throws Exception {
    // Call 4 is the first download (find, lookup and links come first).
    for (int call = 1; call <= 4; call++) {
      google.calls = 0;
      google.faults.put(
          call, new Fault(new PhotosApi.ApiException("sign in", true, false, 401), false));
      assertThrows(PhotosApi.ApiException.class, this::run);
      assertEquals(10, count(ReclaimEngine.State.QUEUED));
    }
  }

  @Test
  public void aChargedReplacementStopsEverything() throws Exception {
    google.charge = 50;
    ReclaimLoop.Result r = run();
    assertEquals(ReclaimLoop.End.CHARGED, r.end());
    assertEquals(1, jobs.size());
    for (int i = 1; i < 10; i++) assertFalse(google.library.get("old" + i).trash());
  }

  @Test
  public void theTimeLimitLeavesTheRestForLater() throws Exception {
    ReclaimLoop.Result r = run(now + 3000);
    assertEquals(ReclaimLoop.End.LATER, r.end());
    assertTrue(r.moved());
    assertTrue(count(ReclaimEngine.State.DONE) > 0);
    assertAllDone(run());
  }

  @Test
  public void slowDownRequestsWaitAtLeastAMinute() {
    assertEquals(60_000, ReclaimLoop.backoff(1, http(429)));
    assertEquals(5_000, ReclaimLoop.backoff(1, http(503)));
    assertEquals(300_000, ReclaimLoop.backoff(20, http(503)));
  }
}
