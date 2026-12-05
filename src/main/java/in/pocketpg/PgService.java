package in.pocketpg;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * A user-started foreground service. The notification is the honest surface:
 * it says what is running and gives a Stop button.
 *
 * This cannot guarantee survival. Android may reclaim the process, an OEM
 * battery manager may stop it, and force-stop always wins. The app reports
 * what it observes rather than claiming otherwise.
 */
public class PgService extends Service {
    static final String ACTION_START = "in.pocketpg.START";
    static final String ACTION_STOP = "in.pocketpg.STOP";
    static final String ACTION_STATUS = "in.pocketpg.STATUS";
    private static final String CHANNEL = "pocketpg";
    private static final int NOTIFY_ID = 41;

    static volatile boolean active = false;

    private PowerManager.WakeLock wakeLock;
    private Thread boot;
    private Thread monitor;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdown();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFY_ID, notification("Starting…"));
        active = true;
        if (ACTION_START.equals(action)) startEngine();
        return START_STICKY;
    }

    private void startEngine() {
        if (boot != null && boot.isAlive()) return;
        acquireWakeLock();
        Engine engine = Engine.get(this);
        boot = new Thread(() -> {
            try {
                engine.start((stage, pct, detail) -> {
                    NotificationManager nm = getSystemService(NotificationManager.class);
                    nm.notify(NOTIFY_ID, notification(stage + " · " + pct + "%"));
                });
                startMonitor();
            } catch (Exception e) {
                Logs.warn("service", "start failed: " + e.getMessage());
                NotificationManager nm = getSystemService(NotificationManager.class);
                nm.notify(NOTIFY_ID, notification("Start failed: " + e.getMessage()));
            }
        }, "pocketpg-boot");
        boot.setDaemon(true);
        boot.start();
    }

    private void startMonitor() {
        if (monitor != null && monitor.isAlive()) return;
        final Store store = new Store(this);
        monitor = new Thread(() -> {
            while (active) {
                try {
                    Thread.sleep(60000);
                } catch (InterruptedException e) {
                    return;
                }
                Engine engine = Engine.get(this);
                NotificationManager nm = getSystemService(NotificationManager.class);
                nm.notify(NOTIFY_ID, notification(engine.postgresUp()
                        ? "PostgreSQL up · " + batteryLine() : "Degraded · " + engine.lastError()));

                // Safe-shutdown policy: only on the owner's terms, never a
                // promise to survive thermal or critical-battery cutoff.
                if (store.getBool("policy.lowBatteryStop", true) && isUnplugged()) {
                    int level = batteryPercent();
                    if (level >= 0 && level <= 8) {
                        Logs.warn("battery", "level " + level + "% unplugged; safe shutdown policy stopped the server");
                        shutdown();
                        return;
                    }
                }
            }
        }, "pocketpg-monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    private String batteryLine() {
        return "battery " + batteryPercent() + "%";
    }

    private int batteryPercent() {
        BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
        return bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
    }

    private boolean isUnplugged() {
        BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
        return bm != null && !bm.isCharging();
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketpg:server");
        wakeLock.setReferenceCounted(false);
        // A partial lock keeps the CPU awake for the database and tunnel; the
        // screen is never forced on. Held until Stop.
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void shutdown() {
        active = false;
        Engine.get(this).stop();
        releaseWakeLock();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (active) {
            Engine.get(this).stop();
        }
        active = false;
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Database server",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("PostgreSQL, the tunnel and backups while they run");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, PgService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setContentTitle("PocketPG")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setOngoing(true)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build())
                .build();
    }
}
