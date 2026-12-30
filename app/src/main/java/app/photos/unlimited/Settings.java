package app.photos.unlimited;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashSet;
import java.util.Set;

public final class Settings {
  private final SharedPreferences prefs;

  public Settings(Context c) {
    prefs = c.getSharedPreferences("settings", 0);
  }

  public boolean enabled() {
    return prefs.getBoolean("enabled", false);
  }

  public boolean wifi() {
    return prefs.getBoolean("wifi", true);
  }

  public boolean charging() {
    return prefs.getBoolean("charging", false);
  }

  public void enabled(boolean value) {
    SharedPreferences.Editor edit = prefs.edit().putBoolean("enabled", value);
    if (value && !enabled()) edit.putLong("enabledSince", System.currentTimeMillis() / 1000);
    edit.commit();
  }

  /** Seconds since epoch when automatic backup was last switched on; 0 if unknown. */
  public long enabledSince() {
    return prefs.getLong("enabledSince", 0);
  }

  /** When the user last said Google Photos backup is off (millis); 0 = never. */
  public long photosBackupOffConfirmed() {
    return prefs.getLong("photosOff", 0);
  }

  public void confirmPhotosBackupOff() {
    prefs.edit().putLong("photosOff", System.currentTimeMillis()).apply();
  }

  /**
   * Evidence that another uploader (normally Google Photos backup) is active: a file created after
   * our backup was enabled was already in the library before we uploaded it.
   */
  public void otherUploader(String name) {
    prefs
        .edit()
        .putLong("otherUploaderAt", System.currentTimeMillis())
        .putInt("otherUploaderCount", prefs.getInt("otherUploaderCount", 0) + 1)
        .putString("otherUploaderName", name)
        .apply();
  }

  public long otherUploaderAt() {
    return prefs.getLong("otherUploaderAt", 0);
  }

  public int otherUploaderCount() {
    return prefs.getInt("otherUploaderCount", 0);
  }

  public String otherUploaderName() {
    return prefs.getString("otherUploaderName", "");
  }

  public void clearOtherUploader() {
    prefs
        .edit()
        .remove("otherUploaderAt")
        .remove("otherUploaderCount")
        .remove("otherUploaderName")
        .apply();
  }

  public void wifi(boolean value) {
    prefs.edit().putBoolean("wifi", value).apply();
  }

  public void charging(boolean value) {
    prefs.edit().putBoolean("charging", value).apply();
  }

  public Set<String> folders() {
    return new HashSet<>(prefs.getStringSet("folders", Set.of()));
  }

  public void folders(Set<String> values) {
    prefs.edit().putStringSet("folders", new HashSet<>(values)).commit();
  }

  public String failure() {
    return prefs.getString("failure", "");
  }

  public void failure(String kind) {
    prefs.edit().putString("failure", kind).apply();
  }

  public String status() {
    return prefs.getString("status", Text.get(R.string.backup_status_initial));
  }

  public void status(String status) {
    prefs.edit().putString("status", status).apply();
  }

  public void lastRun(long now) {
    prefs.edit().putLong("lastRun", now).apply();
  }

  /** Staged copies from an earlier install that are safe to remove once the user agrees. */
  public Set<String> recoveryCleanup() {
    return new HashSet<>(prefs.getStringSet("recoveryCleanup", Set.of()));
  }

  public void recoveryCleanup(Set<String> uris) {
    prefs.edit().putStringSet("recoveryCleanup", new HashSet<>(uris)).apply();
  }

  /** Ownerless staged files (from an earlier install) the user approved for upload. */
  public Set<String> recoveryApproved() {
    return new HashSet<>(prefs.getStringSet("recoveryApproved", Set.of()));
  }

  public void recoveryApproved(Set<String> uris) {
    prefs.edit().putStringSet("recoveryApproved", new HashSet<>(uris)).apply();
  }

  /** Staged files tagged for a different Google account than the connected one. */
  public int recoveryOtherAccount() {
    return prefs.getInt("recoveryOther", 0);
  }

  public void recoveryOtherAccount(int count) {
    prefs.edit().putInt("recoveryOther", count).apply();
  }

  /** Whose Free up may continue by itself: started by the user and not paused. Empty: nobody's. */
  public String reclaimAuto() {
    return prefs.getString("reclaimAutoAccount", "");
  }

  public void reclaimAuto(String account) {
    prefs.edit().putString("reclaimAutoAccount", account).commit();
  }

  /** Why the last Free up run stopped before the end; empty when it finished. */
  public String reclaimNote() {
    return prefs.getString("reclaimNote", "");
  }

  public void reclaimNote(String text) {
    prefs.edit().putString("reclaimNote", text).commit();
  }

  /** Continuations in a row that changed nothing. */
  public int reclaimIdleRuns() {
    return prefs.getInt("reclaimIdleRuns", 0);
  }

  public void reclaimIdleRuns(int count) {
    prefs.edit().putInt("reclaimIdleRuns", count).commit();
  }

  public long lastRun() {
    return prefs.getLong("lastRun", 0);
  }

  /** The daily update check; on unless the user turned it off (also after an upgrade). */
  public boolean updateCheck() {
    return prefs.getBoolean("updateCheck", true);
  }

  /** Orders a finishing check's writes against the user turning the check off. */
  private static final Object UPDATE_LOCK = new Object();

  /** Turning it off forgets what the check found, so the card disappears at once. */
  public void updateCheck(boolean value) {
    synchronized (UPDATE_LOCK) {
      prefs.edit().putBoolean("updateCheck", value).commit();
      if (!value) clearUpdate();
    }
  }

  /** A check's result, dropped if the user turned the check off while it ran. */
  public void storeUpdate(String latest, String etag) {
    synchronized (UPDATE_LOCK) {
      if (!updateCheck()) return;
      prefs.edit().putString("updateLatest", latest).putString("updateEtag", etag).apply();
    }
  }

  public long updateLastAttempt() {
    return prefs.getLong("updateLastAttempt", 0);
  }

  public void updateLastAttempt(long value) {
    prefs.edit().putLong("updateLastAttempt", value).commit();
  }

  /** The newest release's version (X.Y.Z); empty when unknown. */
  public String updateLatest() {
    return prefs.getString("updateLatest", "");
  }


  public String updateEtag() {
    return prefs.getString("updateEtag", "");
  }


  /** The version the user said "Not now" to; the card returns only for a newer one. */
  public String updateDismissed() {
    return prefs.getString("updateDismissed", "");
  }

  public void updateDismissed(String value) {
    prefs.edit().putString("updateDismissed", value).apply();
  }

  public void clearUpdate() {
    prefs
        .edit()
        .remove("updateLastAttempt")
        .remove("updateLatest")
        .remove("updateEtag")
        .remove("updateDismissed")
        .commit();
  }
}
