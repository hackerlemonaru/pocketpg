package in.pocketpg;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * BOOT_COMPLETED recovery, only when the owner has switched it on.
 *
 * After a reboot the app runs in direct-boot-unaware mode until the device is
 * unlocked, and the encrypted keystore (and so the tunnel token) is unavailable
 * before that. The service therefore starts, but the tunnel connects only once
 * the device is unlocked — which the Overview shows as a real state, not a
 * green tick.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Store store = new Store(context);
        if (!store.getBool("policy.bootStart", true)) {
            Logs.add("boot", "boot start disabled by owner");
            return;
        }
        // Android can deliver more than one of the boot actions; the engine is a
        // singleton, so starting it twice only logs twice.
        if (PgService.active) {
            Logs.add("boot", "already running after " + intent.getAction());
            return;
        }
        try {
            Intent svc = new Intent(context, PgService.class).setAction(PgService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            Logs.add("boot", "requested start after " + intent.getAction());
        } catch (Exception e) {
            Logs.warn("boot", "could not start: " + e.getMessage());
        }
    }
}
