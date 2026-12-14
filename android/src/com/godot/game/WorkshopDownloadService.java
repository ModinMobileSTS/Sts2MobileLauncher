package com.godot.game;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;

/** Keeps the process foreground only while the admitted transfers or imports are running. */
public final class WorkshopDownloadService extends Service {
	private static final String CHANNEL = "workshop_downloads";
	private static final int PROGRESS_ID = 0x5355;
	private static final int REVIEW_ID = 0x5356;
	private static final String CANCEL = "com.godot.game.workshop.STOP_TRANSFERS";
	private static final String SESSION = "workshop.transfer.session";
	private static long nextSession = SystemClock.elapsedRealtimeNanos();
	private final Handler main = new Handler(Looper.getMainLooper());
	private WorkshopTransfers transfers;
	private long session;
	private boolean updating;

	static void start(Context context) {
		Intent intent = new Intent(context, WorkshopDownloadService.class);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
		else context.startService(intent);
	}

	@Override public IBinder onBind(Intent intent) {
		return null;
	}

	@Override public int onStartCommand(Intent intent, int flags, int startId) {
		if (intent != null && CANCEL.equals(intent.getAction())) {
			if (transfers == null) stopSelf(startId);
			else if (intent.getLongExtra(SESSION, 0L) == session) transfers.stopTransfers(null);
			return START_NOT_STICKY;
		}
		transfers = WorkshopTransfers.get(this);
		session = ++nextSession;
		try {
			ensureChannel(this);
			Notification notification = progressNotification();
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
				startForeground(PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
			} else startForeground(PROGRESS_ID, notification);
		} catch (IllegalStateException | SecurityException error) {
			transfers.interrupted(this, error);
			finish();
			return START_NOT_STICKY;
		}
		transfers.started(this);
		return START_NOT_STICKY;
	}

	@Override public void onTimeout(int startId, int fgsType) {
		interruptTransfers();
		finish();
	}

	@Override public void onDestroy() {
		main.removeCallbacksAndMessages(null);
		interruptTransfers();
		super.onDestroy();
	}

	private void interruptTransfers() {
		if (transfers != null) {
			transfers.interrupted(this, new IOException(getString(R.string.workshop_transfer_interrupted)));
			transfers = null;
		}
	}

	void finish() {
		transfers = null;
		main.removeCallbacksAndMessages(null);
		updating = false;
		stopForeground(STOP_FOREGROUND_REMOVE);
		stopSelf();
	}

	void refresh() {
		if (updating || !canNotify(this)) return;
		updating = true;
		main.postDelayed(() -> {
			updating = false;
			if (transfers != null && canNotify(this)) getSystemService(NotificationManager.class).notify(PROGRESS_ID, progressNotification());
		}, 750L);
	}

	private Notification progressNotification() {
		int active = 0;
		int percent = 0;
		boolean indeterminate = false;
		String title = getString(R.string.workshop_transfer_channel);
		for (SteamWorkshopActivity.DownloadTask task : transfers.tasks.values()) {
			if (!task.transferring()) continue;
			active++;
			if (active == 1) title = task.item.getTitle();
			percent += task.percent;
			indeterminate |= task.indeterminate || task.importing;
		}
		int queued = transfers.queue.size();
		if (active == 0 && queued > 0) title = transfers.queue.get(0).item.getTitle();
		if (active > 1) title = getString(R.string.workshop_transfer_channel);
		Intent stop = new Intent(this, WorkshopDownloadService.class).setAction(CANCEL).putExtra(SESSION, session);
		PendingIntent cancel = PendingIntent.getService(this, Long.hashCode(session), stop, PendingIntent.FLAG_IMMUTABLE);
		Notification.Builder builder = base(this).setContentTitle(title)
			.setContentText(getString(R.string.workshop_transfer_counts, active, queued))
			.setProgress(100, active == 0 ? 0 : percent / active, active == 0 || indeterminate)
			.setCategory(Notification.CATEGORY_PROGRESS).setOngoing(true)
			.addAction(new Notification.Action.Builder(R.drawable.ic_close_24, getString(R.string.workshop_transfer_stop), cancel).build());
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
		return builder.build();
	}

	static void showReview(Context app, int count) {
		if (!canNotify(app)) return;
		ensureChannel(app);
		Notification notification = base(app).setContentTitle(app.getString(R.string.workshop_transfer_channel))
			.setContentText(app.getString(R.string.workshop_transfer_return, count)).setAutoCancel(true).build();
		app.getSystemService(NotificationManager.class).notify(REVIEW_ID, notification);
	}

	static void clearReview(Context app) {
		app.getSystemService(NotificationManager.class).cancel(REVIEW_ID);
	}

	private static boolean canNotify(Context context) {
		return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
			context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
	}

	private static void ensureChannel(Context context) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
		NotificationChannel channel = new NotificationChannel(CHANNEL, context.getString(R.string.workshop_transfer_channel), NotificationManager.IMPORTANCE_LOW);
		channel.setShowBadge(false);
		channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
		context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
	}

	private static Notification.Builder base(Context context) {
		Intent open = new Intent(context, SteamWorkshopActivity.class)
			.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
			.putExtra(SteamWorkshopActivity.EXTRA_SHOW_DOWNLOADS, true);
		PendingIntent content = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
		Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
			? new Notification.Builder(context, CHANNEL) : new Notification.Builder(context);
		return builder.setSmallIcon(R.drawable.ic_download_24).setContentIntent(content)
			.setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE);
	}
}
