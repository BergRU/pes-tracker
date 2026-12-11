// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 BergRU and contributors
package io.github.bergru.pestracker;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 0.1: экран — карта (WebView + Leaflet), где собака и куда идти. Своё место — GPS телефона, направление — компас. */
public class MainActivity extends Activity implements MeshService.Listener, LocationListener, SensorEventListener {
    static final int REQ_PERM = 1, REQ_GPX = 2;
    static final long SCAN_MS = 10000;

    final Handler h = new Handler(Looper.getMainLooper());
    WebView web;
    boolean pageReady;
    LocationManager lm;
    SensorManager sm;
    Sensor rot;
    float declination;
    float heading = Float.NaN;
    long headPushed;
    BluetoothLeScanner scanner;
    ScanCallback scanCb;
    final Map<String, String> found = new LinkedHashMap<String, String>();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);                 // файлы телефона странице не нужны; android_asset открывается и так
        s.setAllowContentAccess(false);
        s.setUserAgentString(s.getUserAgentString() + " PesTracker/0.2");   // правила тайлов OSM: приложение должно себя называть
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return true; }   // никуда не уходить со своей страницы
            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { return true; }
            @Override public void onPageFinished(WebView v, String url) { pageReady = true; meshChanged(); js("reloadTrack()"); }
        });
        web.addJavascriptInterface(new Bridge(), "App");
        web.loadUrl("file:///android_asset/map.html");
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        sm = (SensorManager) getSystemService(SENSOR_SERVICE);
        rot = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        askPermissions();
    }

    // ---------------------------------------------------------------- разрешения

    String[] needed() {
        List<String> p = new ArrayList<String>();
        p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) { p.add(Manifest.permission.BLUETOOTH_SCAN); p.add(Manifest.permission.BLUETOOTH_CONNECT); }
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> miss = new ArrayList<String>();
        for (String x : p) if (checkSelfPermission(x) != PackageManager.PERMISSION_GRANTED) miss.add(x);
        return miss.toArray(new String[0]);
    }

    void askPermissions() {
        String[] miss = needed();
        if (miss.length > 0) requestPermissions(miss, REQ_PERM);
        else permitted();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_PERM) return;
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION)) toast("Без доступа к местоположению не будет видно, где ты и куда идти");
        if (Build.VERSION.SDK_INT >= 31 && !has(Manifest.permission.BLUETOOTH_CONNECT)) toast("Без разрешения на Bluetooth узел не подключить");
        permitted();
    }

    boolean has(String perm) { return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }

    void permitted() {
        startLocation();
        if (getSharedPreferences(MeshService.PREFS, MODE_PRIVATE).getString(MeshService.P_ADDR, null) != null) startMesh();
    }

    void startMesh() {
        if (Build.VERSION.SDK_INT >= 31 && !has(Manifest.permission.BLUETOOTH_CONNECT)) { askPermissions(); return; }
        Intent i = new Intent(this, MeshService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    // ---------------------------------------------------------------- жизнь экрана

    @Override protected void onResume() {
        super.onResume();
        MeshService.listener = this;
        if (rot != null) sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_UI);
        startLocation();
        meshChanged();
        js("reloadTrack()");
    }

    @Override protected void onPause() {
        MeshService.listener = null;
        if (sm != null) sm.unregisterListener(this);
        try { lm.removeUpdates(this); } catch (Exception ignored) { }
        stopScan();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (MeshService.listener == this) MeshService.listener = null;
        web.destroy();
        super.onDestroy();
    }

    void js(final String code) {
        if (!pageReady) return;
        web.evaluateJavascript(code, null);
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // ---------------------------------------------------------------- MeshService.Listener (главный поток)

    @Override public void meshChanged() {
        MeshService m = MeshService.inst;
        js("onState(" + (m == null ? "{\"link\":\"нет узла\"}" : m.snapshot) + ")");
    }

    @Override public void trackReset() { js("reloadTrack()"); }

    @Override public void trackPoint(double lat, double lon) {
        js(String.format(Locale.ROOT, "onPoint(%.7f,%.7f)", lat, lon));
    }

    @Override public void message(String text) { toast(text); }

    // ---------------------------------------------------------------- где я и куда смотрю

    void startLocation() {
        if (lm == null || !has(Manifest.permission.ACCESS_FINE_LOCATION)) return;
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this);
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 0, this);
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null) onLocationChanged(last);
        } catch (SecurityException ignored) { }
    }

    @Override public void onLocationChanged(Location l) {
        // сетевая точка не перебивает свежую точку GPS
        if (!LocationManager.GPS_PROVIDER.equals(l.getProvider()) && lastGps != null && l.getTime() - lastGps.getTime() < 15000) return;
        if (LocationManager.GPS_PROVIDER.equals(l.getProvider())) lastGps = l;
        declination = new GeomagneticField((float) l.getLatitude(), (float) l.getLongitude(), (float) l.getAltitude(), l.getTime()).getDeclination();
        js(String.format(Locale.ROOT, "onMe(%.7f,%.7f,%.0f)", l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : -1f));
    }

    Location lastGps;

    @Override public void onStatusChanged(String p, int s, Bundle e) { }
    @Override public void onProviderEnabled(String p) { startLocation(); }
    @Override public void onProviderDisabled(String p) { }

    final float[] rm = new float[9], rm2 = new float[9], or = new float[3];

    @Override public void onSensorChanged(SensorEvent e) {
        if (e.sensor.getType() != Sensor.TYPE_ROTATION_VECTOR) return;
        SensorManager.getRotationMatrixFromVector(rm, e.values);
        SensorManager.getOrientation(rm, or);
        if (Math.abs(or[1]) > Math.toRadians(50)) {
            // телефон держат почти вертикально: направление — куда смотрит камера (ось −Z), иначе азимут скачет
            SensorManager.remapCoordinateSystem(rm, SensorManager.AXIS_X, SensorManager.AXIS_Z, rm2);
            SensorManager.getOrientation(rm2, or);
        }
        float az = (float) Math.toDegrees(or[0]) + declination;        // экран закреплён в портрете
        az = (az + 360f) % 360f;
        if (Float.isNaN(heading)) heading = az;
        else {
            float d = ((az - heading + 540f) % 360f) - 180f;             // сглаживание с учётом перехода 359→0
            heading = (heading + d * 0.25f + 360f) % 360f;
        }
        long now = System.currentTimeMillis();
        if (now - headPushed < 150) return;
        headPushed = now;
        js(String.format(Locale.ROOT, "onHead(%.1f)", heading));
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
        if (s.getType() == Sensor.TYPE_ROTATION_VECTOR) js("onCompassAcc(" + a + ")");
    }

    // ---------------------------------------------------------------- поиск узлов

    void startScan() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) { toast("В телефоне нет Bluetooth"); js("onScanDone()"); return; }
        if (Build.VERSION.SDK_INT >= 31 && (!has(Manifest.permission.BLUETOOTH_SCAN) || !has(Manifest.permission.BLUETOOTH_CONNECT))) {
            askPermissions(); js("onScanDone()"); return;
        }
        if (!ad.isEnabled()) {
            try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored) { }
            js("onScanDone()");
            return;
        }
        stopScan();
        found.clear();
        try {
            for (BluetoothDevice d : ad.getBondedDevices()) {           // сопряжённые узлы видны, даже если не рекламируют себя
                String n = d.getName();
                if (n != null && looksLikeNode(n)) found.put(d.getAddress(), n + " (сопряжён)");
            }
        } catch (SecurityException ignored) { }
        pushDevices();
        scanner = ad.getBluetoothLeScanner();
        if (scanner == null) { js("onScanDone()"); return; }
        scanCb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                String n = null;
                try { n = d.getName(); } catch (SecurityException ignored) { }
                if (n == null && r.getScanRecord() != null) n = r.getScanRecord().getDeviceName();
                if (n == null) n = d.getAddress();
                String prev = found.get(d.getAddress());
                if (prev == null || !prev.endsWith("(сопряжён)")) found.put(d.getAddress(), n);
                pushDevices();
            }
            @Override public void onScanFailed(int code) { toast("Поиск не удался (" + code + ")"); js("onScanDone()"); }
        };
        List<ScanFilter> filters = Collections.singletonList(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(MeshService.SVC)).build());
        ScanSettings set = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try { scanner.startScan(filters, set, scanCb); } catch (SecurityException e) { js("onScanDone()"); return; }
        h.removeCallbacks(scanEnd);                      // повторный поиск — таймер старого не обрывает новый
        h.postDelayed(scanEnd, SCAN_MS);
    }

    final Runnable scanEnd = new Runnable() { public void run() { stopScan(); js("onScanDone()"); } };

    static boolean looksLikeNode(String n) {
        return n.toLowerCase(Locale.ROOT).contains("meshtastic") || n.matches(".*_[0-9a-fA-F]{4}$");
    }

    void stopScan() {
        if (scanner != null && scanCb != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanCb = null;
    }

    void pushDevices() {
        JSONArray a = new JSONArray();
        try {
            for (Map.Entry<String, String> e : found.entrySet()) a.put(new JSONObject().put("addr", e.getKey()).put("name", e.getValue()));
        } catch (Exception ignored) { }
        js("onDevices(" + a + ")");
    }

    // ---------------------------------------------------------------- GPX

    void exportGpx() {
        MeshService m = MeshService.inst;
        if (m == null || m.trackSize() == 0) { toast("След пуст"); return; }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/gpx+xml")
                .putExtra(Intent.EXTRA_TITLE, "sobaka-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".gpx");
        try { startActivityForResult(i, REQ_GPX); } catch (Exception e) { toast("Нет приложения для сохранения файлов"); }
    }

    @Override protected void onActivityResult(int code, int res, Intent data) {
        if (code != REQ_GPX || res != RESULT_OK || data == null || data.getData() == null) return;
        MeshService m = MeshService.inst;
        if (m == null) return;
        Uri u = data.getData();
        OutputStream o = null;
        try {
            o = getContentResolver().openOutputStream(u);
            o.write(m.gpx().getBytes(StandardCharsets.UTF_8));
            toast("След сохранён: " + m.trackSize() + " точек");
        } catch (Exception e) {
            toast("Не удалось сохранить: " + e.getMessage());
        } finally {
            try { if (o != null) o.close(); } catch (Exception ignored) { }
        }
    }

    // ---------------------------------------------------------------- мост для страницы (поток моста → главный поток)

    final class Bridge {
        @JavascriptInterface public String track() {
            MeshService m = MeshService.inst;
            return m == null ? "[]" : m.trackJson();
        }

        @JavascriptInterface public void scan() { h.post(new Runnable() { public void run() { startScan(); } }); }

        @JavascriptInterface public void connect(final String addr) {
            if (addr == null || !BluetoothAdapter.checkBluetoothAddress(addr)) return;
            h.post(new Runnable() { public void run() {
                stopScan();
                getSharedPreferences(MeshService.PREFS, MODE_PRIVATE).edit().putString(MeshService.P_ADDR, addr).apply();
                startMesh();
            } });
        }

        @JavascriptInterface public void forget() {
            h.post(new Runnable() { public void run() {
                MeshService m = MeshService.inst;
                if (m != null) m.forget();
                else getSharedPreferences(MeshService.PREFS, MODE_PRIVATE).edit().remove(MeshService.P_ADDR).apply();
                meshChanged();
            } });
        }

        @JavascriptInterface public void dog(final String num) {
            final long n;
            try { n = Long.parseLong(num); } catch (NumberFormatException e) { return; }
            h.post(new Runnable() { public void run() {
                MeshService m = MeshService.inst;
                if (m != null) m.selectDog((int) n);
                else getSharedPreferences(MeshService.PREFS, MODE_PRIVATE).edit().putInt(MeshService.P_DOG, (int) n).apply();
            } });
        }

        @JavascriptInterface public void ask() {
            h.post(new Runnable() { public void run() {
                MeshService m = MeshService.inst;
                if (m != null && m.askDog()) toast("Попросил трекер прислать точку. Ответ может не прийти, если собака далеко");
                else toast("Сначала подключи узел и выбери собаку");
            } });
        }

        @JavascriptInterface public void clearTrack() {
            h.post(new Runnable() { public void run() { MeshService m = MeshService.inst; if (m != null) m.clearTrack(); } });
        }

        @JavascriptInterface public void gpx() { h.post(new Runnable() { public void run() { exportGpx(); } }); }
    }
}
