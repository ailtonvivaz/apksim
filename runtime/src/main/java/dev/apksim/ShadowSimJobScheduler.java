package dev.apksim;

import android.app.JobSchedulerImpl;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.app.job.JobWorkItem;
import android.util.ArrayMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowJobScheduler;

/**
 * JobSchedulerService's one list of the app's jobs, by namespace (JobScheduler.forNamespace): every context's scheduler
 * sees the same jobs, where Robolectric gives each scheduler object its own.
 *
 * <p>And its cap on an app's jobs. MAX_JOBS_PER_APP is 150, but the service compares the jobs already there with
 * {@code >} before it adds the new one, so an app gets 151; after that every schedule is refused, one that would
 * replace a job of the same id too. Work added to a job whose JobInfo is unchanged is not a new schedule.
 *
 * <p>And the work enqueued for each job, in order, which Robolectric drops: {@link JobRun} hands it to the running job.
 * It moves to a job that replaces its own (the same id scheduled again), and goes with a cancel.
 */
@Implements(className = "android.app.JobSchedulerImpl", isInAndroidSdk = false)
public class ShadowSimJobScheduler extends ShadowJobScheduler.ShadowJobSchedulerImpl {
  private static final int MAX_JOBS_PER_APP = 150;
  private static final Map<String, Map<Integer, JobInfo>> JOBS = new LinkedHashMap<>();  // guarded by itself; null: no namespace
  private static final Map<String, Map<Integer, Work>> WORK = new HashMap<>();  // the same way, guarded by JOBS
  private static int lastWorkId;

  @RealObject private JobSchedulerImpl real;

  /** Between tests (SimTestEnvironment.resetState). */
  static void reset() {
    synchronized (JOBS) {
      JOBS.clear();
      WORK.values().forEach(mine -> mine.values().forEach(Work::end));
      WORK.clear();
    }
  }

  @Implementation
  @Override
  public int schedule(JobInfo job) {
    synchronized (JOBS) {
      settle(job.getId());
      int result = checked(job);
      if (result == JobScheduler.RESULT_SUCCESS) replaceWork(job.getId());
      return result;
    }
  }

  private int checked(JobInfo job) {
    synchronized (JOBS) {
      int count = 0;
      for (Map<Integer, JobInfo> m : JOBS.values()) count += m.size();
      if (SystemLimits.ON && count > MAX_JOBS_PER_APP) {
        throw new IllegalStateException("Apps may not schedule more than " + MAX_JOBS_PER_APP + " distinct jobs");
      }
    }
    return add(job);
  }

  /** Robolectric's answer (a test can make jobs fail), and the job in the shared list if it was taken. */
  private int add(JobInfo job) {
    int result = super.schedule(job);
    if (result == JobScheduler.RESULT_SUCCESS) {
      synchronized (JOBS) {
        JOBS.computeIfAbsent(real.getNamespace(), n -> new LinkedHashMap<>()).put(job.getId(), job);
      }
    }
    return result;
  }

  @Implementation
  @Override
  public int enqueue(JobInfo job, JobWorkItem work) {
    synchronized (JOBS) {  // with ended(): the work joins the job, or finds it gone and starts it anew
      settle(job.getId());
      int result = job.equals(getPendingJob(job.getId())) ? add(job) : schedule(job);
      if (result == JobScheduler.RESULT_SUCCESS) {
        work.setWorkId(++lastWorkId);
        work(real.getNamespace(), job.getId()).waiting.add(work);
      }
      return result;
    }
  }

  /**
   * The work of one job as it was last scheduled: what waits, and what its run took and has not completed. A run keeps
   * the one it started with, so a run whose job was cancelled or replaced meanwhile gets nothing of the new job's.
   */
  static final class Work {
    private final Deque<JobWorkItem> waiting = new ArrayDeque<>();
    private final Map<Integer, JobWorkItem> taken = new LinkedHashMap<>();
    private boolean gone;  // its job is over, was cancelled or replaced
    volatile JobRun run;  // the last that started with it

    private void end() {
      waiting.clear();
      taken.clear();
      gone = true;
    }
  }

  /** The work of that job as it is now. */
  static Work workOf(JobScheduler js, int id) {
    synchronized (JOBS) {
      return work(js.getNamespace(), id);
    }
  }

  private static Work work(String namespace, int id) {
    return WORK.computeIfAbsent(namespace, n -> new HashMap<>()).computeIfAbsent(id, i -> new Work());
  }

  /** Ends the job whose run is over: BackgroundWork sees that only at its next turn, and what comes now is another job's. */
  private void settle(int id) {
    Map<Integer, Work> mine = WORK.get(real.getNamespace());
    Work work = mine == null ? null : mine.get(id);
    if (work != null && work.run != null && work.run.isFinished()) ended(real, id, work);
  }

  /** A new job in place of the one with its id gets that one's work, what a run holds first (JobStatus.stopTrackingJobLocked). */
  private void replaceWork(int id) {
    Map<Integer, Work> mine = WORK.get(real.getNamespace());
    Work old = mine == null ? null : mine.remove(id);
    if (old == null) return;
    Work next = work(real.getNamespace(), id);
    next.waiting.addAll(old.taken.values());
    next.waiting.addAll(old.waiting);
    old.end();
  }

  private void dropWork(int id) {
    Map<Integer, Work> mine = WORK.get(real.getNamespace());
    Work old = mine == null ? null : mine.remove(id);
    if (old != null) old.end();
  }

  /** The next item for a run, delivered once more; null when none waits, which ends a run that holds none. */
  static JobWorkItem take(Work work) {
    synchronized (JOBS) {
      if (work.run.isFinished()) return null;
      JobWorkItem item = work.waiting.poll();
      if (item == null) {
        if (work.taken.isEmpty()) work.run.finish();  // here, so that no work can come in between
        return null;
      }
      item.bumpDeliveryCount();
      work.taken.put(item.getWorkId(), item);
      return item;
    }
  }

  /** Whether the run held that item; also true once its job is gone, so that the app does not crash, as on a device. */
  static boolean complete(Work work, int workId) {
    synchronized (JOBS) {
      return work.gone || work.taken.remove(workId) != null;
    }
  }

  /**
   * The end of the run of a job, which goes with its work, completed or not. A periodic job stays, and so does one
   * scheduled anew during the run or since.
   */
  static void ended(JobScheduler js, int id, Work work) {
    synchronized (JOBS) {
      if (work.gone) return;
      JobInfo j = js.getPendingJob(id);
      if (j != null && !j.isPeriodic()) {
        js.cancel(id);
      } else {
        WORK.get(js.getNamespace()).remove(id);
        work.end();
      }
    }
  }

  @Implementation
  @Override
  public void cancel(int id) {
    super.cancel(id);
    synchronized (JOBS) {
      dropWork(id);
      Map<Integer, JobInfo> mine = JOBS.get(real.getNamespace());
      if (mine != null && mine.remove(id) != null && mine.isEmpty()) JOBS.remove(real.getNamespace());
    }
  }

  @Implementation
  @Override
  public void cancelAll() {
    super.cancelAll();
    synchronized (JOBS) {
      JOBS.remove(real.getNamespace());
      Map<Integer, Work> mine = WORK.remove(real.getNamespace());
      if (mine != null) mine.values().forEach(Work::end);
    }
  }

  @Implementation
  protected void cancelInAllNamespaces() {
    super.cancelAll();
    reset();
  }

  @Implementation
  @Override
  public List<JobInfo> getAllPendingJobs() {
    synchronized (JOBS) {
      Map<Integer, JobInfo> mine = JOBS.get(real.getNamespace());
      return mine == null ? new ArrayList<>() : new ArrayList<>(mine.values());
    }
  }

  @Implementation
  protected Map<String, List<JobInfo>> getPendingJobsInAllNamespaces() {
    Map<String, List<JobInfo>> all = new ArrayMap<>();
    synchronized (JOBS) {
      JOBS.forEach((namespace, jobs) -> all.put(namespace, new ArrayList<>(jobs.values())));
    }
    return all;
  }

  @Implementation
  @Override
  public JobInfo getPendingJob(int id) {
    synchronized (JOBS) {
      Map<Integer, JobInfo> mine = JOBS.get(real.getNamespace());
      return mine == null ? null : mine.get(id);
    }
  }
}
