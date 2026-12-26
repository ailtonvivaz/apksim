package dev.apksim;

import static org.robolectric.Shadows.shadowOf;

import android.app.Notification;
import android.app.Service;
import android.app.job.IJobCallback;
import android.app.job.IJobService;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.app.job.JobWorkItem;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteException;
import java.util.HashMap;
import java.util.Map;
import org.robolectric.android.controller.ServiceController;

/**
 * One run of a job, JobServiceContext's part: the callback its JobParameters carry. A JobService is called directly. Any
 * other service is started through the binder its onBind returns, all a device's scheduler ever uses: androidx's
 * JobIntentService is a plain Service with a JobServiceEngine. The engine calls back from the app's worker threads.
 *
 * <p>The job ends when the app says so (jobFinished, onStartJob answering false), or when it asks for more work, there is
 * none, and all it took is completed. Work it took and did not complete is given out again by the job's next run.
 */
final class JobRun extends IJobCallback.Stub {
  final ServiceController<? extends Service> service;
  private final JobScheduler scheduler;
  private final int id;
  private final Map<Integer, JobWorkItem> taken = new HashMap<>();  // guarded by this
  private boolean finished;  // guarded by this

  JobRun(JobScheduler scheduler, int id, ServiceController<? extends Service> service) {
    this.scheduler = scheduler;
    this.id = id;
    this.service = service;
  }

  /** On the main thread, the service created. */
  void start(JobInfo j) throws RemoteException {
    JobParameters p = new JobParameters(this, null, id, j.getExtras(), j.getTransientExtras(), j.getClipData(), 0, false,
        j.isExpedited(), j.isUserInitiated(), null, null, null);
    if (service.get() instanceof JobService s) {
      if (!s.onStartJob(p)) finish();
      return;
    }
    IBinder binder = service.get().onBind(new Intent().setComponent(j.getService()));
    if (binder == null) throw new IllegalStateException("onBind of " + j.getService().getShortClassName() + " returned null");
    IJobService.Stub.asInterface(binder).startJob(p);
  }

  boolean isFinished() {
    synchronized (this) {
      if (finished) return true;
    }
    return service.get() instanceof JobService s && shadowOf(s).getIsJobFinished();  // Robolectric keeps its jobFinished
  }

  private synchronized void finish() {
    finished = true;
  }

  /** Once the run is over: what the app took and never completed goes back, first in line. */
  synchronized void giveBack() {
    ShadowSimJobScheduler.giveBack(scheduler, id, taken.values());
    taken.clear();
  }

  @Override
  public synchronized JobWorkItem dequeueWork(int jobId) {
    if (finished) return null;
    JobWorkItem work = ShadowSimJobScheduler.takeWork(scheduler, id);
    if (work != null) taken.put(work.getWorkId(), work);
    else if (taken.isEmpty()) finished = true;
    return work;
  }

  @Override
  public synchronized boolean completeWork(int jobId, int workId) {
    return taken.remove(workId) != null;
  }

  @Override
  public void acknowledgeStartMessage(int jobId, boolean ongoing) {
    if (!ongoing) finish();
  }

  @Override
  public void jobFinished(int jobId, boolean reschedule) {
    finish();
  }

  @Override public void acknowledgeStopMessage(int jobId, boolean reschedule) {}
  @Override public void acknowledgeGetTransferredDownloadBytesMessage(int jobId, int workId, long bytes) {}
  @Override public void acknowledgeGetTransferredUploadBytesMessage(int jobId, int workId, long bytes) {}
  @Override public void handleAbandonedJob(int jobId) {}
  @Override public void updateEstimatedNetworkBytes(int jobId, JobWorkItem item, long down, long up) {}
  @Override public void updateTransferredNetworkBytes(int jobId, JobWorkItem item, long down, long up) {}
  @Override public void setNotification(int jobId, int id, Notification notification, int policy) {}

  // Robolectric's instrumented Binder has this, which javac does not see (as LaunchBroadcasts').
  @Override
  public Object $$robo$getData() {
    try {
      return android.os.Binder.class.getField("__robo_data__").get(this);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
