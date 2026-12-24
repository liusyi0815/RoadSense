package com.roadsense.collector.location;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.roadsense.collector.RecordingConfig;
import com.roadsense.collector.session.RecordingSession;

/**
 * GPS（LocationManager.GPS_PROVIDER），每秒一筆寫入 gps.csv。
 */
public class GpsRecorder implements LocationListener {

    /** 即時狀態（不可變）。speedKmh / accuracyM 為 null 代表沒有值。 */
    public static final class Stats {
        public final boolean permissionGranted;
        public final boolean providerEnabled;
        public final boolean hasFix;
        public final Float speedKmh;
        public final Float accuracyM;

        public Stats(boolean permissionGranted, boolean providerEnabled, boolean hasFix,
                     Float speedKmh, Float accuracyM) {
            this.permissionGranted = permissionGranted;
            this.providerEnabled = providerEnabled;
            this.hasFix = hasFix;
            this.speedKmh = speedKmh;
            this.accuracyM = accuracyM;
        }
    }

    private final Context context;
    private final LocationManager locationManager;
    private final MutableLiveData<Stats> stats = new MutableLiveData<>(new Stats(false, false, false, null, null));
    private boolean running = false;
    private volatile RecordingSession session;

    public GpsRecorder(Context context) {
        this.context = context;
        this.locationManager = context.getSystemService(LocationManager.class);
    }

    public LiveData<Stats> getStats() {
        return stats;
    }

    public Stats currentStats() {
        return stats.getValue();
    }

    public void setSession(RecordingSession session) {
        this.session = session;
    }

    private boolean hasPermission() {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 必須在主執行緒呼叫。 */
    @SuppressLint("MissingPermission")
    public void start() {
        if (running) return;
        boolean granted = hasPermission();
        boolean enabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        stats.setValue(new Stats(granted, enabled, false, null, null));
        if (!granted) return;
        locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                RecordingConfig.GPS_INTERVAL_MS,
                0f,
                this,
                Looper.getMainLooper());
        running = true;
    }

    public void stop() {
        if (!running) return;
        locationManager.removeUpdates(this);
        running = false;
    }

    @Override
    public void onLocationChanged(@NonNull Location l) {
        RecordingSession s = session;
        if (s != null) {
            StringBuilder sb = new StringBuilder();
            sb.append(s.time(l.getElapsedRealtimeNanos())).append(',');
            sb.append(l.getLatitude()).append(',');
            sb.append(l.getLongitude()).append(',');
            if (l.hasAltitude()) sb.append(l.getAltitude());
            sb.append(',');
            if (l.hasSpeed()) sb.append(l.getSpeed());
            sb.append(',');
            if (l.hasBearing()) sb.append(l.getBearing());
            sb.append(',');
            if (l.hasAccuracy()) sb.append(l.getAccuracy());
            sb.append(',').append(l.getTime());
            sb.append(',').append(l.getElapsedRealtimeNanos());
            s.gps.writeLine(sb.toString());
        }
        Stats cur = stats.getValue();
        stats.setValue(new Stats(
                cur == null || cur.permissionGranted,
                true,
                true,
                l.hasSpeed() ? l.getSpeed() * 3.6f : null,
                l.hasAccuracy() ? l.getAccuracy() : null));
    }

    // minSdk 26：舊版 Android 的 LocationListener 這些方法沒有預設實作，必須覆寫。
    @Override
    public void onProviderEnabled(@NonNull String provider) {
        Stats c = stats.getValue();
        stats.setValue(new Stats(c != null && c.permissionGranted, true, c != null && c.hasFix,
                c != null ? c.speedKmh : null, c != null ? c.accuracyM : null));
    }

    @Override
    public void onProviderDisabled(@NonNull String provider) {
        Stats c = stats.getValue();
        stats.setValue(new Stats(c != null && c.permissionGranted, false, false, null, null));
    }

    @Override
    @Deprecated
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }
}
