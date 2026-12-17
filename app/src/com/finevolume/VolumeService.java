package com.finevolume;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.provider.Settings;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * Keeps the fine volume working while the app isn't on screen. Android 17 ignores volume
 * changes from apps in the background unless they run a foreground service, so this runs
 * as one, with a silent, minimised notification. It does no work of its own between volume
 * changes: it only listens for them.
 */
public class VolumeService extends Service implements VolumeEngine.Listener {
    static final String ACTION_STOP = "com.finevolume.STOP";
    private static final String CHANNEL = "status";
    private static final int NOTIFICATION_ID = 1;
    static final String VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    static final String EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    static final String EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE";

    private static boolean sRunning;

    private VolumeEngine engine;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean registered;

    static boolean isRunning() {
        return sRunning;
    }

    static void start(Context c) {
        Intent i = new Intent(c, VolumeService.class);
        try {
            c.startForegroundService(i);
        } catch (RuntimeException e) {
            // Android limits starting it from the background; the app or a reboot starts it
            Log.w(VolumeEngine.TAG, "couldn't start the service: " + e);
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, VolumeService.class));
    }

    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return;
            int value = intent.getIntExtra(EXTRA_VALUE, -1);
            if (value >= 0) engine.onSystemVolumeChanged(value);
        }
    };

    /**
     * Backup for the broadcast above, which newer Android versions may not send to apps:
     * the phone saves each stream's volume in system settings, so a change there means
     * someone may have moved it. Only fires when a setting changes, so it costs nothing idle.
     */
    private final ContentObserver settingsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            if (uri != null && !uri.toString().contains("volume")) return;
            engine.onSystemVolumeChanged(engine.stockIndex());
        }
    };

    private final BroadcastReceiver sessionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1);
            if (AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(intent.getAction())) {
                engine.addSession(session);
            } else {
                engine.removeSession(session);
            }
        }
    };

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            resyncSoon();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            resyncSoon();
        }
    };

    private final Runnable resync = new Runnable() {
        @Override
        public void run() {
            engine.syncFromSystem();
        }
    };

    private void resyncSoon() {
        handler.removeCallbacks(resync);
        handler.postDelayed(resync, 1500);
    }

    private final Runnable refreshNotification = new Runnable() {
        @Override
        public void run() {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        engine = VolumeEngine.get(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Fine Volume running",
                NotificationManager.IMPORTANCE_MIN);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.setDescription("Shown while Fine Volume keeps its finer steps working");
        nm.createNotificationChannel(ch);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Prefs.setEnabled(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        if (!sRunning) {
            sRunning = true;
            register();
            engine.addListener(this);
            engine.start();
        }
        return START_STICKY;
    }

    private void register() {
        if (registered) return;
        registered = true;
        // Both come from other apps or the system, so the receivers must be open to them
        registerReceiver(volumeReceiver, new IntentFilter(VOLUME_CHANGED), Context.RECEIVER_EXPORTED);
        IntentFilter f = new IntentFilter();
        f.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        registerReceiver(sessionReceiver, f, Context.RECEIVER_EXPORTED);
        AudioManager am = getSystemService(AudioManager.class);
        am.registerAudioDeviceCallback(deviceCallback, handler);
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, settingsObserver);
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        handler.removeCallbacksAndMessages(null);
        if (registered) {
            unregisterReceiver(volumeReceiver);
            unregisterReceiver(sessionReceiver);
            getSystemService(AudioManager.class).unregisterAudioDeviceCallback(deviceCallback);
            getContentResolver().unregisterContentObserver(settingsObserver);
            registered = false;
        }
        engine.removeListener(this);
        engine.stop();
        super.onDestroy();
    }

    @Override
    public void onVolumeChanged() {
        // Coalesce: holding a volume button changes the level many times a second
        handler.removeCallbacks(refreshNotification);
        handler.postDelayed(refreshNotification, 700);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, VolumeService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text = "Media volume " + engine.level() + " of " + engine.total();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("Fine Volume is on")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "Turn off", stopPi).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
