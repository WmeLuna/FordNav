package dev.codex.fordnavdisplay;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

/** Keeps GPS speed available while the display feature is enabled. */
public final class SpeedLocationService extends Service {
    static final String ACTION_SYNC_CONNECTION = "dev.codex.fordnavdisplay.SYNC_CONNECTION";
    private static final String ACTION_STOP = "dev.codex.fordnavdisplay.STOP_SPEED";
    private static final String CHANNEL_ID = "ford_nav_speed";
    private static final int NOTIFICATION_ID = 804;
    private static final long LOCATION_INTERVAL_MS = 1_000;
    private static final long SPEED_STALE_MS = 12_000;
    private static final float MAX_ACCEPTED_LOCATION_ACCURACY_M = 50f;
    private static final float STILLNESS_ACCURACY_M = 30f;
    private static final float SLOW_SPEED_MPS = 3f;
    private static final float MAX_DERIVED_SPEED_MPS = 70f;
    private static final int STILLNESS_SAMPLE_COUNT = 15;
    // Car-idle vibration varies by mount and engine; allow a wider magnitude spread than
    // Vela's in-dash baseline so a stopped phone still overrides a bogus GPS velocity.
    private static final float STILLNESS_STDDEV_MPS2 = 0.5f;

    private LocationManager locations;
    private boolean syncConnected;
    private boolean receiverRegistered;
    private String activeProvider;
    private int lastSpeed = Integer.MIN_VALUE;
    private long lastFixElapsed;
    private Location lastFix;
    private final float[] accelerationMagnitudes = new float[STILLNESS_SAMPLE_COUNT];
    private int accelerationSampleCount;
    private int nextAccelerationSample;
    private boolean still;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable staleCheck = this::clearStaleSpeed;
    private SensorManager sensors;
    private Sensor accelerometer;
    private final SensorEventListener accelerationListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent event) {
            float x = event.values[0], y = event.values[1], z = event.values[2];
            accelerationMagnitudes[nextAccelerationSample] = (float) Math.sqrt(x * x + y * y + z * z);
            nextAccelerationSample = (nextAccelerationSample + 1) % accelerationMagnitudes.length;
            accelerationSampleCount = Math.min(accelerationSampleCount + 1, accelerationMagnitudes.length);
            still = accelerationSampleCount == accelerationMagnitudes.length
                    && standardDeviation(accelerationMagnitudes) < STILLNESS_STDDEV_MPS2;
        }
        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    };
    private final BroadcastReceiver connectionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            syncConnected = intent.getBooleanExtra("connected", false);
            if (syncConnected) {
                startStillnessDetection();
                startLocationUpdates();
            } else {
                stopStillnessDetection();
                stopLocationUpdates("Waiting for SYNC");
            }
            refreshForegroundNotification();
        }
    };
    private final LocationListener locationListener = new LocationListener() {
        @Override public void onLocationChanged(Location location) {
            recordLocation(location);
        }

        @Override public void onProviderDisabled(String provider) {
            if (provider.equals(activeProvider)) {
                stopLocationUpdates("Location services unavailable");
                startLocationUpdates();
            }
        }

        @Override public void onProviderEnabled(String provider) {
            if (syncConnected && activeProvider == null) startLocationUpdates();
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
    };

    static void ensureStarted(Context context) {
        if (!hasLocationPermission(context)) {
            setStatus(context, "Location access needed for MPH");
            return;
        }
        LocationManager manager = context.getSystemService(LocationManager.class);
        boolean providerAvailable = manager != null && manager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        if (!providerAvailable) {
            setStatus(context, "Turn on Location for MPH");
            return;
        }
        Intent intent = new Intent(context, SpeedLocationService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, SpeedLocationService.class));
    }

    static void syncConnectionChanged(Context context, boolean connected) {
        context.sendBroadcast(new Intent(ACTION_SYNC_CONNECTION).setPackage(context.getPackageName())
                .putExtra("connected", connected));
    }

    static boolean hasLocationPermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private static void setStatus(Context context, String status) {
        context.getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE)
                .edit().putString("speed_status", status).putString("speed_mph", "").apply();
    }

    @Override public void onCreate() {
        super.onCreate();
        locations = getSystemService(LocationManager.class);
        sensors = getSystemService(SensorManager.class);
        if (sensors != null) accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        IntentFilter filter = new IntentFilter(ACTION_SYNC_CONNECTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(connectionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(connectionReceiver, filter);
        receiverRegistered = true;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(true);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (!hasLocationPermission(this)) {
            setStatus(this, "Location access needed for MPH");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        syncConnected = getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE)
                .getBoolean("sync_connected", false);
        createNotificationChannel();
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        if (syncConnected) {
            startStillnessDetection();
            startLocationUpdates();
        } else stopLocationUpdates("Waiting for SYNC");
        return START_NOT_STICKY;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                    "SYNC speed display", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return builder.setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Ford SYNC speed display")
                .setContentText(syncConnected ? "Using GPS speed for the SYNC display" : "Waiting for SYNC Bluetooth")
                .setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true).build();
    }

    private void refreshForegroundNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
    }

    private void startLocationUpdates() {
        if (!syncConnected || locations == null) return;
        if (!hasLocationPermission(this)) {
            publishSpeed(null, "Location access needed for MPH");
            return;
        }
        String provider = null;
        try {
            boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            if (fine && locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) provider = LocationManager.GPS_PROVIDER;
            if (provider == null) {
                publishSpeed(null, "Turn on Location for MPH");
                return;
            }
            if (provider.equals(activeProvider)) return;
            stopLocationUpdates("Waiting for GPS speed");
            locations.requestLocationUpdates(provider, LOCATION_INTERVAL_MS, 0f, locationListener, Looper.getMainLooper());
            activeProvider = provider;
            publishStatus("Waiting for GPS speed");
            DiagnosticLog.info(this, "speed_location_started", "provider=" + provider);
        } catch (SecurityException | IllegalArgumentException error) {
            activeProvider = null;
            publishSpeed(null, "Speed location unavailable");
            DiagnosticLog.error(this, "speed_location_start_failed", error);
        }
    }

    private void stopLocationUpdates(String status) {
        if (locations != null && activeProvider != null) {
            try { locations.removeUpdates(locationListener); } catch (RuntimeException ignored) { }
            DiagnosticLog.info(this, "speed_location_stopped", "provider=" + activeProvider);
        }
        activeProvider = null;
        handler.removeCallbacks(staleCheck);
        lastFixElapsed = 0;
        lastFix = null;
        if (status != null) publishSpeed(null, status);
    }

    private void recordLocation(Location location) {
        if (location == null || !LocationManager.GPS_PROVIDER.equals(location.getProvider())
                || (location.hasAccuracy() && location.getAccuracy() > MAX_ACCEPTED_LOCATION_ACCURACY_M)) {
            if (lastSpeed == Integer.MIN_VALUE) publishStatus("Waiting for GPS speed");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        double dtSeconds = lastFixElapsed == 0 ? 0 : (now - lastFixElapsed) / 1000.0;
        Location previous = dtSeconds >= 0.2 && dtSeconds <= 5.0 ? lastFix : null;
        float movedMeters = previous == null ? 0 : location.distanceTo(previous);
        float speedMps = location.hasSpeed() ? location.getSpeed()
                : previous == null ? 0 : (float) Math.min(MAX_DERIVED_SPEED_MPS, movedMeters / dtSeconds);
        boolean wideFix = location.hasAccuracy() && location.getAccuracy() > STILLNESS_ACCURACY_M;
        // A bad GPS velocity can report several MPH at a complete stop. The accelerometer
        // stillness window is independent of that velocity, so trust it even above SLOW_SPEED_MPS.
        if (still || (speedMps < SLOW_SPEED_MPS && wideFix)) speedMps = 0;
        int mph = Math.max(0, Math.min(999, Math.round(speedMps * 2.2369363f)));
        lastFixElapsed = now;
        lastFix = new Location(location);
        if (mph != lastSpeed) {
            lastSpeed = mph;
            getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                    .putString("speed_mph", Integer.toString(mph)).putString("speed_status", mph + " MPH")
                    .apply();
        }
        handler.removeCallbacks(staleCheck);
        handler.postDelayed(staleCheck, SPEED_STALE_MS);
    }

    private static float standardDeviation(float[] values) {
        float mean = 0;
        for (float value : values) mean += value;
        mean /= values.length;
        float variance = 0;
        for (float value : values) {
            float delta = value - mean;
            variance += delta * delta;
        }
        return (float) Math.sqrt(variance / values.length);
    }

    private void startStillnessDetection() {
        if (sensors == null || accelerometer == null || accelerationSampleCount > 0) return;
        sensors.registerListener(accelerationListener, accelerometer, 100_000, handler);
    }

    private void stopStillnessDetection() {
        if (sensors != null) sensors.unregisterListener(accelerationListener);
        accelerationSampleCount = 0;
        nextAccelerationSample = 0;
        still = false;
    }

    private void clearStaleSpeed() {
        if (lastFixElapsed == 0 || SystemClock.elapsedRealtime() - lastFixElapsed < SPEED_STALE_MS) return;
        lastFixElapsed = 0;
        lastSpeed = Integer.MIN_VALUE;
        lastFix = null;
        publishSpeed(null, "Waiting for GPS speed");
        DiagnosticLog.info(this, "speed_location_stale", "cleared speed after GPS updates stopped");
    }

    private void publishStatus(String status) {
        getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit().putString("speed_status", status).apply();
    }

    private void publishSpeed(String mph, String status) {
        lastSpeed = mph == null ? Integer.MIN_VALUE : Integer.parseInt(mph);
        getSharedPreferences(NavNotificationListener.PREFS, MODE_PRIVATE).edit()
                .putString("speed_mph", mph == null ? "" : mph).putString("speed_status", status).apply();
    }

    @Override public void onDestroy() {
        stopStillnessDetection();
        stopLocationUpdates(null);
        publishSpeed(null, "Off");
        if (receiverRegistered) {
            try { unregisterReceiver(connectionReceiver); } catch (RuntimeException ignored) { }
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
