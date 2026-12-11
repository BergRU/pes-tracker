// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 BergRU and contributors
package io.github.bergru.pestracker;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/** 0.1: связь со своим узлом Meshtastic по Bluetooth, точки узлов и след собаки.
 *  Служба переднего плана: связь и запись следа живут и с выключенным экраном. Всё состояние — в главном потоке. */
public class MeshService extends Service implements Mesh.Sink {
    static final String TAG = "meshdog";
    // служба и характеристики Meshtastic по Bluetooth LE (открытое описание протокола)
    static final UUID SVC = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd");
    static final UUID TO_RADIO = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7");
    static final UUID FROM_RADIO = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002");
    static final UUID FROM_NUM = UUID.fromString("ed9da18b-2e5b-4f8f-ab3e-e8d4e3b9e9ff");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final String PREFS = "meshdog", P_ADDR = "addr", P_DOG = "dog";
    static final String CHANNEL = "link";
    static final int NOTE_ID = 1;
    static final int TRACK_MAX = 50000;
    static final long RECONNECT_MS = 5000, OP_TIMEOUT_MS = 15000, CONNECT_TIMEOUT_MS = 20000, PUBLISH_MS = 300;
    static final int AUTH_FAILS_MAX = 3;
    static final int OP_READ = 0, OP_WRITE = 1, OP_NOTIFY = 2;

    interface Listener {
        void meshChanged();
        void trackReset();
        void trackPoint(double lat, double lon);
        void message(String text);
    }

    static volatile MeshService inst;
    static Listener listener;

    final Handler h = new Handler(Looper.getMainLooper());
    final Mesh mesh = new Mesh(this);
    final ArrayList<double[]> track = new ArrayList<double[]>();   // {широта, долгота, секунды эпохи}; доступ под synchronized(track)
    final SecureRandom rnd = new SecureRandom();
    SharedPreferences prefs;
    String addr;
    int dogNum;
    boolean want;          // держать связь (служба запущена и узел выбран)
    BluetoothGatt gatt;
    BluetoothGattCharacteristic toRadio, fromRadio, fromNum;
    String link = "нет узла";
    String nodeName = "";
    boolean ready;
    final ArrayDeque<Object[]> ops = new ArrayDeque<Object[]>();   // {вид, данные}; GATT делает одно действие за раз
    boolean busy, readQueued;
    volatile String snapshot = "{\"link\":\"нет узла\"}";
    boolean bondWait;

    final Runnable reconnect = new Runnable() { public void run() { connect(); } };
    final Runnable opTimeout = new Runnable() {
        public void run() { Log.w(TAG, "GATT: нет ответа"); drop("узел не отвечает"); }
    };

    // ---------------------------------------------------------------- жизнь службы

    @Override public void onCreate() {
        super.onCreate();
        inst = this;
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        dogNum = prefs.getInt(P_DOG, 0);
        mesh.keep = dogNum;
        loadTrack();
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        registerReceiver(btReceiver, f);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTE_ID, note("Подключаюсь к узлу…"));
        } catch (Exception e) {            // Android 12+: перезапуск из фона может не пустить в передний план — тогда ждём открытия экрана
            Log.w(TAG, "startForeground", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        String a = prefs.getString(P_ADDR, null);
        if (a == null) { stopSelf(); return START_NOT_STICKY; }
        if (!a.equals(addr) || gatt == null) { addr = a; want = true; close(); connect(); }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        want = false;
        h.removeCallbacksAndMessages(null);
        close();
        try { unregisterReceiver(btReceiver); } catch (Exception ignored) { }
        inst = null;
        link = "нет узла";
        ready = false;
        publishNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    Notification note(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Связь с узлом", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        return b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentTitle(getString(R.string.app_name))
                .setContentText(text).setContentIntent(pi).setOngoing(true).build();
    }

    void updateNote(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        try { nm.notify(NOTE_ID, note(text)); } catch (SecurityException ignored) { }   // нет разрешения на уведомления — не беда
    }

    // ---------------------------------------------------------------- Bluetooth

    boolean canConnect() {
        return Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    void connect() {
        h.removeCallbacks(reconnect);
        if (!want || addr == null || gatt != null) return;
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) { setLink("в телефоне нет Bluetooth"); return; }
        if (!ad.isEnabled()) { setLink("Bluetooth выключен"); return; }
        if (!canConnect()) { setLink("нет разрешения на Bluetooth"); return; }
        try {
            BluetoothDevice d = ad.getRemoteDevice(addr);
            setLink("подключаюсь…");
            gatt = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) { retryLater("не удалось начать подключение"); return; }
            armWatchdog();                 // узел не ответил на подключение — не висеть вечно
        } catch (Exception e) {
            Log.w(TAG, "connect", e);
            retryLater("ошибка подключения");
        }
    }

    void close() {
        h.removeCallbacks(opTimeout);
        ops.clear();
        busy = false; readQueued = false; ready = false;
        toRadio = fromRadio = fromNum = null;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
    }

    /** Сторож этапов подключения (connect → MTU → службы): если ответа нет 20 с — переподключиться. */
    void armWatchdog() {
        h.removeCallbacks(opTimeout);
        h.postDelayed(opTimeout, CONNECT_TIMEOUT_MS);
    }

    /** Связь потеряна: закрыть и через 5 с попробовать снова. */
    void drop(String why) {
        close();
        retryLater(why);
    }

    void retryLater(String why) {
        gatt = null;
        setLink(why);
        if (want) { h.removeCallbacks(reconnect); h.postDelayed(reconnect, RECONNECT_MS); }
    }

    void setLink(String s) {
        link = s;
        updateNote(ready ? "Узел на связи" + (nodeName.isEmpty() ? "" : ": " + nodeName) : "Узел: " + s);
        publish();
    }

    final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(final BluetoothGatt g, final int status, final int state) {
            h.post(new Runnable() { public void run() { onConn(g, status, state); } });
        }

        @Override public void onMtuChanged(final BluetoothGatt g, int mtu, int status) {
            h.post(new Runnable() { public void run() { if (g == gatt && !g.discoverServices()) drop("не удалось прочитать службы узла"); } });
        }

        @Override public void onServicesDiscovered(final BluetoothGatt g, final int status) {
            h.post(new Runnable() { public void run() { onServices(g, status); } });
        }

        @Override public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, final int status) {
            h.post(new Runnable() { public void run() { opDone(g, status, OP_NOTIFY, null); } });
        }

        @Override public void onCharacteristicWrite(final BluetoothGatt g, BluetoothGattCharacteristic c, final int status) {
            h.post(new Runnable() { public void run() { opDone(g, status, OP_WRITE, null); } });
        }

        // устаревший вызов, но Android 13+ продолжает его делать ради совместимости, а значение уже лежит в характеристике
        @Override public void onCharacteristicRead(final BluetoothGatt g, BluetoothGattCharacteristic c, final int status) {
            byte[] v = c.getValue();
            final byte[] value = v == null ? new byte[0] : v.clone();
            h.post(new Runnable() { public void run() { opDone(g, status, OP_READ, value); } });
        }

        @Override public void onCharacteristicChanged(final BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (!FROM_NUM.equals(c.getUuid())) return;
            h.post(new Runnable() { public void run() { if (g == gatt) queueRead(); } });
        }
    };

    void onConn(BluetoothGatt g, int status, int state) {
        if (g != gatt) { try { g.close(); } catch (Exception ignored) { } return; }
        if (state == BluetoothProfile.STATE_CONNECTED) {
            setLink("читаю узел…");
            armWatchdog();
            if (!g.requestMtu(512) && !g.discoverServices()) drop("не удалось прочитать службы узла");
        } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
            boolean wasReady = ready;
            drop(wasReady ? "связь с узлом потеряна" : "узел не подключился (" + status + ")");
            if (wasReady) message("Связь с узлом потеряна, переподключаюсь");
        }
    }

    void onServices(BluetoothGatt g, int status) {
        if (g != gatt) return;
        h.removeCallbacks(opTimeout);                     // дальше сторожит очередь операций
        BluetoothGattService s = g.getService(SVC);
        if (status != BluetoothGatt.GATT_SUCCESS || s == null) {
            want = false;
            close();
            setLink("это не узел Meshtastic");
            message("Это устройство не узел Meshtastic — выбери другое");
            prefs.edit().remove(P_ADDR).apply();
            stopSelf();
            return;
        }
        toRadio = s.getCharacteristic(TO_RADIO);
        fromRadio = s.getCharacteristic(FROM_RADIO);
        fromNum = s.getCharacteristic(FROM_NUM);
        if (toRadio == null || fromRadio == null) { drop("у узла нет нужных характеристик"); return; }
        mesh.clear();
        if (fromNum != null) {
            g.setCharacteristicNotification(fromNum, true);
            if (fromNum.getDescriptor(CCCD) != null) ops.add(new Object[]{OP_NOTIFY, null});
        }
        int nonce;
        do { nonce = 1 + rnd.nextInt(0x7ffffffe); } while (nonce == Mesh.NONCE_ONLY_CONFIG || nonce == Mesh.NONCE_ONLY_NODES);
        mesh.configId = nonce;
        ops.add(new Object[]{OP_WRITE, Mesh.wantConfig(nonce)});
        setLink("получаю список узлов…");
        pump();
    }

    void queueRead() {
        if (readQueued || gatt == null || fromRadio == null) return;
        readQueued = true;
        ops.add(new Object[]{OP_READ, null});
        pump();
    }

    void send(byte[] toRadioMsg) {
        ops.add(new Object[]{OP_WRITE, toRadioMsg});
        pump();
    }

    @SuppressWarnings("deprecation")
    void pump() {
        if (busy || gatt == null || ops.isEmpty()) return;
        Object[] op = ops.poll();
        int kind = (Integer) op[0];
        boolean ok;
        try {
            if (kind == OP_READ) {
                readQueued = false;
                ok = gatt.readCharacteristic(fromRadio);
            } else if (kind == OP_WRITE) {
                toRadio.setValue((byte[]) op[1]);
                toRadio.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ok = gatt.writeCharacteristic(toRadio);
            } else {
                BluetoothGattDescriptor d = fromNum.getDescriptor(CCCD);
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                ok = gatt.writeDescriptor(d);
            }
        } catch (SecurityException e) {
            ok = false;
        }
        if (!ok) { drop("узел не принял команду"); return; }
        busy = true;
        h.removeCallbacks(opTimeout);
        h.postDelayed(opTimeout, OP_TIMEOUT_MS);
    }

    void opDone(BluetoothGatt g, int status, int kind, byte[] value) {
        if (g != gatt) return;
        busy = false;
        h.removeCallbacks(opTimeout);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            if (needsPairing(status)) { pair(); return; }
            drop("ошибка обмена с узлом (" + status + ")");
            return;
        }
        if (kind == OP_WRITE) {
            queueRead();                                   // ответ на команду ждёт в FromRadio
        } else if (kind == OP_READ) {
            if (value.length > 0) {
                try { mesh.fromRadio(value, System.currentTimeMillis()); }
                catch (RuntimeException e) { Log.w(TAG, "битое сообщение от узла", e); }
                queueRead();                               // читать, пока очередь узла не опустеет
            }
        }
        pump();
    }

    // ---------------------------------------------------------------- сопряжение (PIN узла)

    static boolean needsPairing(int status) {
        return status == 5 || status == 8 || status == 15 || status == 137;   // нет аутентификации / шифрования
    }

    void pair() {
        if (gatt == null) return;
        BluetoothDevice d = gatt.getDevice();
        close();
        try {
            if (d.getBondState() == BluetoothDevice.BOND_NONE) {
                bondWait = true;
                setLink("сопряжение: введи PIN узла");
                message("Телефон спросит PIN: он на экране узла, у узлов без экрана обычно 123456");
                if (!d.createBond()) { bondWait = false; retryLater("сопряжение не началось"); }
                return;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "bond", e);
        }
        // сопряжение есть, а узел всё равно не пускает: ключ на узле сброшен (перепрошит, сброс настроек)
        if (++authFails >= AUTH_FAILS_MAX) {
            want = false;
            setLink("сопряжение устарело");
            message("Узел не принимает старое сопряжение. Удали узел в настройках Bluetooth телефона и подключись заново");
            return;
        }
        retryLater("узел просит сопряжение");
    }

    int authFails;

    final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) {
                int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                if (s == BluetoothAdapter.STATE_ON && want) { h.removeCallbacks(reconnect); h.postDelayed(reconnect, 1000); }
                else if (s == BluetoothAdapter.STATE_OFF) { close(); setLink("Bluetooth выключен"); }
                return;
            }
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || addr == null || !addr.equalsIgnoreCase(d.getAddress()) || !bondWait) return;
            int st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
            if (st == BluetoothDevice.BOND_BONDED) { bondWait = false; h.removeCallbacks(reconnect); h.postDelayed(reconnect, 500); }
            else if (st == BluetoothDevice.BOND_NONE) { bondWait = false; retryLater("сопряжение не удалось — проверь PIN"); }
        }
    };

    // ---------------------------------------------------------------- Mesh.Sink

    @Override public void position(Mesh.Node n, Mesh.Pos p, boolean live) {
        if (n.num != dogNum || dogNum == 0) return;
        addTrack(p, live);
    }

    @Override public void changed() {
        Mesh.Node me = mesh.nodes.get(mesh.myNum);
        if (me != null) nodeName = me.name();
        publish();
    }

    @Override public void configDone() {
        ready = true;
        authFails = 0;
        setLink("на связи");
        message("Узел на связи" + (nodeName.isEmpty() ? "" : ": " + nodeName));
    }

    @Override public void rebooted() {
        if (gatt == null) return;
        ready = false;
        h.postDelayed(new Runnable() { public void run() { drop("узел перезагрузился"); } }, 200);
    }

    // ---------------------------------------------------------------- собака и её след

    void selectDog(int num) {
        if (num == dogNum) return;
        dogNum = num;
        mesh.keep = num;
        prefs.edit().putInt(P_DOG, num).apply();
        loadTrack();
        Mesh.Node n = mesh.nodes.get(num);
        if (n != null && n.pos != null) addTrack(n.pos, false);
        if (listener != null) listener.trackReset();
        publish();
    }

    File trackFile(int num) { return new File(getFilesDir(), String.format(Locale.ROOT, "track-%08x.csv", num)); }

    void loadTrack() {
        synchronized (track) {
            track.clear();
            if (dogNum == 0) return;
            File f = trackFile(dogNum);
            if (!f.exists()) return;
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    String[] a = line.split(",");
                    if (a.length < 3) continue;
                    try { track.add(new double[]{Double.parseDouble(a[1]), Double.parseDouble(a[2]), Long.parseLong(a[0])}); }
                    catch (NumberFormatException ignored) { }
                }
                boolean trim = track.size() > TRACK_MAX;
                while (track.size() > TRACK_MAX) track.remove(0);
                if (trim) rewriteTrack(f);                     // файл не растёт без конца
            } catch (Exception e) {
                Log.w(TAG, "след не прочитан", e);
            } finally {
                try { if (r != null) r.close(); } catch (Exception ignored) { }
            }
        }
    }

    /** Переписать файл следа тем, что в памяти (вызывать под synchronized(track)). */
    void rewriteTrack(File f) {
        File tmp = new File(f.getPath() + ".tmp");
        Writer w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8);
            for (double[] t : track) w.write(String.format(Locale.ROOT, "%d,%.7f,%.7f\n", (long) t[2], t[0], t[1]));
            w.close(); w = null;
            if (!tmp.renameTo(f)) Log.w(TAG, "след не переписан");
        } catch (Exception e) {
            Log.w(TAG, "след не переписан", e);
        } finally {
            try { if (w != null) w.close(); } catch (Exception ignored) { }
        }
    }

    /** Время точки в следе — по часам телефона: живая точка — когда пришла; точка из базы узлов — её время, но не из будущего.
     *  Время от узла не доверяем: поле from в Meshtastic не подписано, а часы трекера могут врать. */
    void addTrack(Mesh.Pos p, boolean live) {
        long now = System.currentTimeMillis() / 1000;
        long t = live ? now : (p.time > 0 ? Math.min(p.time, now) : 0);
        if (t == 0) return;                                                              // точка без времени из базы — не в след
        synchronized (track) {
            if (!track.isEmpty()) {
                double[] last = track.get(track.size() - 1);
                if (!live && t <= (long) last[2]) return;                                // старая точка из базы узлов
                if (last[0] == p.lat && last[1] == p.lon && t - (long) last[2] < 60) return;   // та же точка ещё раз
            }
            track.add(new double[]{p.lat, p.lon, t});
            if (track.size() > TRACK_MAX) track.remove(0);
        }
        Writer w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(trackFile(dogNum), true), StandardCharsets.UTF_8);
            w.write(String.format(Locale.ROOT, "%d,%.7f,%.7f\n", t, p.lat, p.lon));
        } catch (Exception e) {
            Log.w(TAG, "след не записан", e);
        } finally {
            try { if (w != null) w.close(); } catch (Exception ignored) { }
        }
        if (listener != null) listener.trackPoint(p.lat, p.lon);
    }

    void clearTrack() {
        synchronized (track) { track.clear(); }
        if (dogNum != 0) trackFile(dogNum).delete();
        if (listener != null) listener.trackReset();
        publish();
    }

    String trackJson() {
        StringBuilder sb = new StringBuilder("[");
        synchronized (track) {
            for (int i = 0; i < track.size(); i++) {
                double[] t = track.get(i);
                if (i > 0) sb.append(',');
                sb.append(String.format(Locale.ROOT, "[%.7f,%.7f]", t[0], t[1]));
            }
        }
        return sb.append(']').toString();
    }

    int trackSize() { synchronized (track) { return track.size(); } }

    String gpx() {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        Mesh.Node n = mesh.nodes.get(dogNum);
        String name = n != null ? n.name() : String.format(Locale.ROOT, "!%08x", dogNum);
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
          .append("<gpx version=\"1.1\" creator=\"Пёс-трекер\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk><name>")
          .append(xml(name)).append("</name><trkseg>\n");
        synchronized (track) {
            for (double[] t : track) {
                sb.append(String.format(Locale.ROOT, "<trkpt lat=\"%.7f\" lon=\"%.7f\"><time>%s</time></trkpt>\n",
                        t[0], t[1], iso.format(new Date((long) t[2] * 1000L))));
            }
        }
        return sb.append("</trkseg></trk>\n</gpx>\n").toString();
    }

    static String xml(String s) {
        s = s.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]", "");   // управляющие символы недопустимы в XML
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Попросить трекер собаки прислать точку сейчас. */
    boolean askDog() {
        if (!ready || dogNum == 0) return false;
        Mesh.Node n = mesh.nodes.get(dogNum);
        send(Mesh.askPosition(dogNum, n != null ? n.channel : 0, rnd.nextInt()));
        return true;
    }

    void forget() {
        want = false;
        prefs.edit().remove(P_ADDR).apply();
        close();
        mesh.clear();
        setLink("нет узла");
        stopSelf();
    }

    void message(String s) { if (listener != null) listener.message(s); }

    // ---------------------------------------------------------------- снимок для экрана

    /** Обновить экран не чаще раза в 300 мс: в оживлённом канале сообщения идут пачками. */
    void publish() {
        if (publishPending) return;
        publishPending = true;
        h.postDelayed(publishR, PUBLISH_MS);
    }

    boolean publishPending;
    final Runnable publishR = new Runnable() { public void run() { publishPending = false; publishNow(); } };

    void publishNow() {
        try {
            JSONObject o = new JSONObject();
            o.put("link", link);
            o.put("ready", ready);
            o.put("node", nodeName);
            o.put("my", mesh.myNum & 0xffffffffL);
            o.put("trackLen", trackSize());
            JSONArray arr = new JSONArray();
            for (Mesh.Node n : mesh.list()) {
                JSONObject j = node(n);
                if (n.num == mesh.myNum) j.put("me", true);
                arr.put(j);
                if (n.num == dogNum && dogNum != 0) o.put("dog", j);
            }
            if (dogNum != 0 && !o.has("dog")) {
                JSONObject j = new JSONObject();
                j.put("num", dogNum & 0xffffffffL);
                j.put("id", String.format(Locale.ROOT, "!%08x", dogNum));
                j.put("name", String.format(Locale.ROOT, "!%08x", dogNum));
                o.put("dog", j);
            }
            o.put("nodes", arr);
            snapshot = o.toString();
        } catch (JSONException e) {
            Log.w(TAG, "publish", e);
        }
        if (listener != null) listener.meshChanged();
    }

    static JSONObject node(Mesh.Node n) throws JSONException {
        JSONObject j = new JSONObject();
        j.put("num", n.num & 0xffffffffL);
        j.put("id", n.id());
        j.put("name", n.name());
        j.put("short", n.shortName);
        j.put("heard", n.heard());
        if (n.battery >= 0) j.put("batt", n.battery);
        if (n.hops >= 0) j.put("hops", n.hops);
        if (n.rssi != 0) j.put("rssi", n.rssi);
        if (n.rssi != 0 && !Float.isNaN(n.snr) && !Float.isInfinite(n.snr)) j.put("snr", (double) n.snr);
        if (n.pos != null) {
            j.put("lat", n.pos.lat);
            j.put("lon", n.pos.lon);
            j.put("t", n.pos.time);
            j.put("prec", Mesh.precisionMeters(n.pos.precision));
        }
        return j;
    }
}
