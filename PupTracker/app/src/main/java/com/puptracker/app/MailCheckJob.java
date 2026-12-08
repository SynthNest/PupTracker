package com.puptracker.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.util.Log;

/**
 * Background checks (2.5.9): with Live notifications off, Pup Tracker still looks at the relay computer now and then
 * while it's closed, without a permanent notification. Android runs this job about every half hour when the phone has
 * a network, later when the phone is asleep or the app is rarely used (Android decides; it's never instant). Each run
 * opens the relay lines for a few seconds, takes the letters waiting there (merged and announced as with Live
 * notifications, see LanSync.checkMail), and closes them again.
 *
 * <p>Nothing new is sent anywhere: the same sealed letters, to the same relay computer of the couple's own. With Live
 * notifications on, the job isn't scheduled (the phone listens all the time then).
 */
public class MailCheckJob extends JobService {
    private static final String TAG = "PupCheck";
    static final int JOB_ID = 7400;
    static final long EVERY_MS = 30 * 60_000L;
    private static final long FLEX_MS = 10 * 60_000L;
    private static final long RUN_MS = 30_000;

    private volatile Thread worker;

    /** Whether background checks should run now: wanted, Live notifications off, and a relay to check. */
    static boolean wanted(Context c) {
        return LiveAlerts.checksOn(c) && !LiveAlerts.isOn(c) && SyncHub.lanSync(c).canCheckMail();
    }

    /** Schedule or cancel the job to match the settings. Safe to call often (an existing schedule is kept). */
    static void sync(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        try {
            if (!wanted(c)) { if (scheduled(js)) js.cancel(JOB_ID); return; }
            if (scheduled(js)) return;
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(c, MailCheckJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true); // again after a reboot
            if (Build.VERSION.SDK_INT >= 24) b.setPeriodic(EVERY_MS, FLEX_MS); else b.setPeriodic(EVERY_MS);
            js.schedule(b.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "background checks not scheduled: " + e.getClass().getSimpleName());
        }
    }

    private static boolean scheduled(JobScheduler js) {
        for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_ID) return true;
        return false;
    }

    @Override public boolean onStartJob(final JobParameters params) {
        if (!wanted(this)) { sync(this); return false; }
        LiveAlerts.ensureChannels(this);
        Thread t = new Thread(() -> {
            int reached = 0;
            try { reached = SyncHub.lanSync(this).checkMail(RUN_MS); }
            catch (RuntimeException e) { Log.w(TAG, "check failed: " + e.getClass().getSimpleName()); }
            if (BuildConfig.DEBUG) Log.d(TAG, "checked the relay: " + reached + " line(s) reached");
            worker = null;
            jobFinished(params, false); // the next run comes with the period
        }, "pup-mail-check");
        t.setDaemon(true);
        worker = t;
        t.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Thread t = worker;
        if (t != null) t.interrupt(); // checkMail closes the lines on its way out
        return false;
    }
}
