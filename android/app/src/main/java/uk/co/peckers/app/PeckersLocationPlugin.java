package uk.co.peckers.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Answers one question for the web app: is this phone's location coming from a
 * fake-location app? Android marks such fixes as mock. What happens next is the
 * server's decision (peckers-cashflow lib/geofence-verify.ts); this only reads
 * the flag, and answers null whenever it can't tell.
 */
@CapacitorPlugin(name = "PeckersLocation")
public class PeckersLocationPlugin extends Plugin {

    private static final long FRESH_WAIT_MS = 5_000L;
    // A last-known fix older than this says nothing about where the phone is now.
    private static final long RECENT_NANOS = 2L * 60L * 1_000_000_000L;

    @PluginMethod
    public void checkSimulated(PluginCall call) {
        Context context = getContext();
        if (!hasLocationPermission(context)) {
            resolve(call, null);
            return;
        }
        LocationManager manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) {
            resolve(call, null);
            return;
        }

        Boolean recent = recentVerdict(manager);
        String provider = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            ? LocationManager.GPS_PROVIDER
            : manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ? LocationManager.NETWORK_PROVIDER : null;
        if (provider == null) {
            resolve(call, recent);
            return;
        }

        AtomicBoolean done = new AtomicBoolean(false);
        Handler main = new Handler(Looper.getMainLooper());
        Runnable timeout = () -> {
            if (done.compareAndSet(false, true)) resolve(call, recent);
        };
        main.postDelayed(timeout, FRESH_WAIT_MS);

        try {
            requestOneFix(context, manager, provider, location -> {
                if (!done.compareAndSet(false, true)) return;
                main.removeCallbacks(timeout);
                resolve(call, location == null ? recent : Boolean.valueOf(isMock(location)));
            });
        } catch (SecurityException | IllegalArgumentException e) {
            if (done.compareAndSet(false, true)) {
                main.removeCallbacks(timeout);
                resolve(call, recent);
            }
        }
    }

    private interface FixCallback {
        void onFix(Location location);
    }

    @SuppressWarnings({ "deprecation", "MissingPermission" })
    private void requestOneFix(Context context, LocationManager manager, String provider, FixCallback callback) {
        if (Build.VERSION.SDK_INT >= 30) {
            manager.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(context), callback::onFix);
            return;
        }
        // All four methods are implemented: before API 30 they are abstract on the
        // device, and a missing one crashes when the system calls it.
        manager.requestSingleUpdate(
            provider,
            new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    callback.onFix(location);
                }

                @Override
                public void onStatusChanged(String p, int status, Bundle extras) {}

                @Override
                public void onProviderEnabled(String p) {}

                @Override
                public void onProviderDisabled(String p) {}
            },
            Looper.getMainLooper()
        );
    }

    /** True if any recent last-known fix was mocked, false if one was real, else null. */
    @SuppressWarnings("MissingPermission")
    private Boolean recentVerdict(LocationManager manager) {
        Boolean verdict = null;
        long now = SystemClock.elapsedRealtimeNanos();
        for (String provider : manager.getProviders(true)) {
            Location last;
            try {
                last = manager.getLastKnownLocation(provider);
            } catch (SecurityException | IllegalArgumentException e) {
                continue;
            }
            if (last == null || now - last.getElapsedRealtimeNanos() > RECENT_NANOS) continue;
            if (isMock(last)) return Boolean.TRUE;
            verdict = Boolean.FALSE;
        }
        return verdict;
    }

    @SuppressWarnings("deprecation")
    private static boolean isMock(Location location) {
        return Build.VERSION.SDK_INT >= 31 ? location.isMock() : location.isFromMockProvider();
    }

    private static boolean hasLocationPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private static void resolve(PluginCall call, Boolean simulated) {
        JSObject result = new JSObject();
        result.put("simulated", simulated == null ? JSONObject.NULL : simulated);
        call.resolve(result);
    }
}
