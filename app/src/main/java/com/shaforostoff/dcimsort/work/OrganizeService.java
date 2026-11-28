package com.shaforostoff.dcimsort.work;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import com.shaforostoff.dcimsort.R;
import com.shaforostoff.dcimsort.codec.NativeCodecs;
import com.shaforostoff.dcimsort.data.MediaImage;
import com.shaforostoff.dcimsort.data.MediaRepository;
import com.shaforostoff.dcimsort.util.Sdk;
import com.shaforostoff.dcimsort.util.ThreadPlanner;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service that runs the Organize job: resolves each photo's target folder (newest
 * first), then moves or recompresses it across a small worker pool. Shows progress + a Stop action
 * in its notification and survives Activity recreation. Stopping is graceful (no orphaned files).
 */
public class OrganizeService extends Service {
    public static final String ACTION_START = "com.shaforostoff.dcimsort.START";
    public static final String ACTION_STOP = "com.shaforostoff.dcimsort.STOP";

    private static final String CHANNEL_ID = "organize";
    private static final int NOTI_ID = 1001;
    /** Progress is published to the UI and the notification at most this often. */
    private static final long UI_PUBLISH_INTERVAL_MS = 250;

    /** Listener for the foreground UI. */
    public interface Listener {
        void onProgress(int done, int total, String folder);
        void onDone(int moved, int skipped, int failed, boolean stopped, List<String> folders);
    }

    // Last-known state so a freshly-bound Activity renders immediately.
    public static volatile boolean RUNNING = false;
    public static volatile int P_DONE, P_TOTAL;
    public static volatile String P_FOLDER = "";
    private static volatile Listener listener;

    public static void setListener(Listener l) {
        listener = l;
    }

    private final AtomicBoolean stop = new AtomicBoolean(false);
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile String currentFolder = "";
    private volatile long lastPublishAt = 0;
    private Thread control;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stop.set(true);
            return START_NOT_STICKY;
        }
        if (RUNNING) {
            return START_NOT_STICKY;
        }
        OrganizeRequest req = OrganizeRequest.take();
        if (req == null || req.images == null || req.images.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        RUNNING = true;
        stop.set(false);
        P_DONE = 0;
        P_TOTAL = req.images.size();
        P_FOLDER = "";

        createChannel();
        startInForeground(buildNotification(0, P_TOTAL, ""));

        control = new Thread(() -> run(req), "organize-control");
        control.start();
        return START_NOT_STICKY;
    }

    /**
     * Android 15+ allows dataSync services 6 hours a day and crashes the app unless the service
     * stops within seconds. Stop now; the control thread lets the photos in flight finish (the
     * journal covers a kill meanwhile) and reports a stopped run.
     */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stop.set(true);
        stopSelf();
    }

    private void run(OrganizeRequest req) {
        MediaRepository repo = new MediaRepository(this);
        TargetResolver targets = new TargetResolver(this, repo, req.groupMode);
        OrganizeJournal journal = new OrganizeJournal(this);
        Mover mover = new Mover(this, journal);
        mover.recover();
        Recompressor rc = new Recompressor(this, repo);

        long maxPixels = 0;
        if (req.mode.recompresses()) {
            for (MediaImage img : req.images) {
                maxPixels = Math.max(maxPixels, (long) img.width * img.height);
            }
        }
        int workers = ThreadPlanner.workerCount(this, req.mode.heavyEncode, maxPixels);

        // Unbounded queue on purpose: a bounded one with CallerRunsPolicy made this thread run
        // tasks too, one more concurrent decode than the planner allows.
        ExecutorService pool = Executors.newFixedThreadPool(
                workers, ThreadPlanner.backgroundFactory("organize"));

        final int total = req.images.size();
        final boolean skipLowGain = req.skipLowGain;
        final double keepRatio = SizeEstimator.keepRatio(req.minGainPercent);
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger moved = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final Set<String> destFolders = ConcurrentHashMap.newKeySet();

        for (final MediaImage img : req.images) {
            if (stop.get()) break;
            // execute(), not submit(): the task body already catches Throwable, so a Future would
            // only add a per-image object retained until the run ends.
            pool.execute(() -> {
                if (stop.get()) return;
                try {
                    String folder = targets.folderFor(img);
                    currentFolder = folder;
                    String srcRel = req.sourceRelativePath != null
                            ? req.sourceRelativePath : img.relativePath;
                    boolean recompress = req.mode.recompresses() && !(req.skipFavorites && img.favorite);
                    // Copy (keep original) when the user asked, or when the source isn't movable
                    // in place (e.g. a Google Photos cloud pick with no MediaStore row).
                    boolean copy = req.keepOriginal || !img.isMovable();
                    File temp = recompress
                            ? rc.compressToTemp(img.readUri(), req.mode, req.quality) : null;
                    // skip-low-gain: too little saved → keep the original bytes as they are.
                    boolean lowGain = lowGain(skipLowGain, keepRatio, temp, img);
                    if (lowGain) {
                        temp.delete();
                        temp = null;
                    }
                    Mover.Outcome o;
                    try {
                        if (copy && folder == null && temp == null && img.isMovable()) {
                            // No new folder and no new bytes: a copy would only duplicate the
                            // photo in place. A null temp here is a failed encode or low gain.
                            o = recompress && !lowGain
                                    ? Mover.Outcome.FAILED : Mover.Outcome.SKIPPED;
                        } else if (copy) {
                            // A null temp (no recompress, low gain, or failed encode) copies exactly.
                            o = outcome(mover.importCopy(
                                    img, temp, req.mode, srcRel, folder, req.volumeName));
                        } else if (!recompress || lowGain) {
                            o = mover.move(img, srcRel, folder);
                        } else {
                            o = outcome(temp != null && mover.publishRecompressed(
                                    img, temp, req.mode, srcRel, folder, req.volumeName));
                        }
                    } finally {
                        if (temp != null) temp.delete();
                    }
                    if (o == Mover.Outcome.MOVED) {
                        moved.incrementAndGet();
                        // Destination subfolders that received a file, for the completion summary.
                        if (folder != null && !folder.isEmpty()) destFolders.add(folder);
                    } else if (o == Mover.Outcome.SKIPPED) {
                        skipped.incrementAndGet();
                    } else {
                        failed.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failed.incrementAndGet();
                    android.util.Log.e("DCIMSort", "organize error: " + img.contentUri(), t);
                } finally {
                    int d = done.incrementAndGet();
                    publish(d, total, currentFolder);
                }
            });
        }

        pool.shutdown();
        try {
            while (!pool.awaitTermination(200, TimeUnit.MILLISECONDS)) {
                if (stop.get()) {
                    pool.shutdownNow();
                    pool.awaitTermination(30, TimeUnit.SECONDS);
                    break;
                }
            }
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
        journal.close();

        // The batch just freed a burst of large native encode buffers (jpegli/libavif). Nudge the
        // native allocator to hand those pages back to the OS instead of caching them while idle.
        NativeCodecs.purgeMemory();

        boolean stopped = stop.get();
        List<String> folders = new ArrayList<>(destFolders);
        Collections.sort(folders);
        main.post(() -> {
            Listener l = listener;
            if (l != null) l.onDone(moved.get(), skipped.get(), failed.get(), stopped, folders);
        });
        finishService();
    }

    private static Mover.Outcome outcome(boolean ok) {
        return ok ? Mover.Outcome.MOVED : Mover.Outcome.FAILED;
    }

    /**
     * Skip-low-gain test: true when the compressed {@code temp} saved too little (its size exceeds
     * {@code keepRatio} of the original, see {@link SizeEstimator#keepRatio(int)}), so the original
     * should be kept.
     */
    private static boolean lowGain(boolean skipLowGain, double keepRatio, File temp, MediaImage img) {
        return skipLowGain && temp != null && img.size > 0
                && temp.length() > img.size * keepRatio;
    }

    /**
     * Records progress and, at most a few times a second, pushes it to the UI and the notification.
     * The statics are always current, so a resuming Activity reads them directly and never misses
     * the final state; posting every completed image would only flood the main looper to nudge a
     * progress bar. The last update always goes through.
     */
    private void publish(int done, int total, String folder) {
        P_DONE = done;
        P_TOTAL = total;
        P_FOLDER = folder;
        long now = System.currentTimeMillis();
        boolean last = done == total;
        if (now - lastPublishAt < UI_PUBLISH_INTERVAL_MS && !last) return;
        lastPublishAt = now;
        main.post(() -> {
            Listener l = listener;
            if (l != null) l.onProgress(done, total, folder);
        });
        // Once stopped, the service may already be gone: a late update would leave a notification.
        if (stop.get()) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTI_ID, buildNotification(done, total, folder));
    }

    private void finishService() {
        RUNNING = false;
        if (Sdk.atLeastQ()) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    // ---- Notification -------------------------------------------------------

    private void createChannel() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, getString(R.string.organize_channel_name),
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void startInForeground(Notification n) {
        if (Sdk.atLeastQ()) {
            startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTI_ID, n);
        }
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(int done, int total, String folder) {
        Intent stopIntent = new Intent(this, OrganizeService.class).setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopPi = PendingIntent.getService(this, 0, stopIntent, flags);

        Notification.Builder b;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle(getString(R.string.organize_notification_title))
                .setContentText(getString(R.string.organizing_progress, done, total,
                        folder == null ? "" : folder))
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setProgress(Math.max(1, total), done, total <= 0)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        getString(R.string.stop), stopPi);
        return b.build();
    }

    // ---- Static helpers for the Activity ------------------------------------

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, OrganizeService.class).setAction(ACTION_START);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, OrganizeService.class).setAction(ACTION_STOP);
        ctx.startService(i);
    }
}
