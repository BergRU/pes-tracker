// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 BergRU and contributors
package io.github.bergru.pestracker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 0.1: сеть Meshtastic глазами приложения — узлы и их последние точки, разобранные из сообщений FromRadio.
 *  Чистая Java без Android: проверяется тестом tests/MeshTest.java на компьютере. */
final class Mesh {
    // порты приложений Meshtastic (PortNum)
    static final int PORT_POSITION = 3, PORT_NODEINFO = 4, PORT_TELEMETRY = 67;
    // особые номера запроса настроек: «только настройки» и «только узлы» — нам нужны и узлы с точками, поэтому их не берём
    static final int NONCE_ONLY_CONFIG = 69420, NONCE_ONLY_NODES = 69421;

    static final class Pos {
        double lat, lon;
        int alt;
        long time;       // время точки по GPS трекера, секунды эпохи; 0 — не знаем
        int precision;   // точность канала в битах (precision_bits); 0 или 32 — полная
    }

    static final class Node {
        int num;
        String longName = "", shortName = "";
        Pos pos;
        long heardMs;        // когда телефон последний раз что-то от него получил (часы телефона)
        long lastHeardSec;   // когда его слышал узел (из базы узлов), секунды эпохи
        int battery = -1;
        int channel;
        float snr;
        int rssi;
        int hops = -1;

        String id() { return String.format(Locale.ROOT, "!%08x", num); }

        String name() {
            if (!longName.isEmpty()) return longName;
            if (!shortName.isEmpty()) return shortName;
            return id();
        }

        /** Когда о нём было последнее известие, мс эпохи (0 — никогда). */
        long heard() { return Math.max(heardMs, lastHeardSec * 1000L); }
    }

    interface Sink {
        /** Новая точка узла. live — пришла по эфиру сейчас, а не из сохранённой базы узлов. */
        void position(Node n, Pos p, boolean live);
        void changed();
        void configDone();
        void rebooted();
    }

    static final int NODES_MAX = 500;   // в открытом канале узлов может быть сколько угодно: держим не больше, давно не слышанных вытесняем

    final Map<Integer, Node> nodes = new LinkedHashMap<Integer, Node>();
    int myNum;
    int keep;           // узел, который не вытесняется (собака)
    int configId;
    private final Sink sink;

    Mesh(Sink sink) { this.sink = sink; }

    Node node(int num) {
        Node n = nodes.get(num);
        if (n == null) {
            if (nodes.size() >= NODES_MAX) evict();
            n = new Node(); n.num = num; nodes.put(num, n);
        }
        return n;
    }

    private void evict() {
        Node old = null;
        for (Node x : nodes.values()) {
            if (x.num == myNum || x.num == keep) continue;
            if (old == null || x.heard() < old.heard()) old = x;
        }
        if (old != null) nodes.remove(old.num);
    }

    ArrayList<Node> list() { return new ArrayList<Node>(nodes.values()); }

    void clear() { nodes.clear(); myNum = 0; }

    /** Одно сообщение FromRadio. Битое сообщение бросает исключение — вызывающий его пропускает. */
    void fromRadio(byte[] d, long nowMs) {
        Proto r = new Proto(d);
        boolean changed = false;
        while (r.more()) {
            int f = r.next();
            switch (f) {
                case 2: changed |= packet(r.sub(), nowMs); break;           // packet: MeshPacket
                case 3: {                                                   // my_info: MyNodeInfo
                    Proto m = r.sub();
                    while (m.more()) { if (m.next() == 1 && m.wire() == 0) myNum = (int) m.varint(); else m.skip(); }
                    changed = true;
                    break;
                }
                case 4: nodeInfo(r.sub()); changed = true; break;           // node_info: NodeInfo
                case 7: {                                                   // config_complete_id
                    int id = (int) r.varint();
                    if (id == configId) sink.configDone();
                    break;
                }
                case 8: r.skip(); sink.rebooted(); break;                   // rebooted
                default: r.skip();
            }
        }
        if (changed) sink.changed();
    }

    private void nodeInfo(Proto r) {
        int num = 0;
        String longName = null, shortName = null;
        Pos pos = null;
        long lastHeard = 0;
        int battery = -1, channel = -1, hops = -1;
        float snr = 0;
        boolean hasSnr = false;
        while (r.more()) {
            int f = r.next();
            if (f == 1 && r.wire() == 0) num = (int) r.varint();
            else if (f == 2 && r.wire() == 2) {                              // user: User
                Proto u = r.sub();
                while (u.more()) {
                    int g = u.next();
                    if (g == 2 && u.wire() == 2) longName = u.str();
                    else if (g == 3 && u.wire() == 2) shortName = u.str();
                    else u.skip();
                }
            } else if (f == 3 && r.wire() == 2) pos = position(r.sub());
            else if (f == 4 && r.wire() == 5) { snr = r.flt(); hasSnr = true; }
            else if (f == 5 && r.wire() == 5) lastHeard = r.fixed32() & 0xffffffffL;
            else if (f == 6 && r.wire() == 2) battery = deviceBattery(r.sub());
            else if (f == 7 && r.wire() == 0) channel = (int) r.varint();
            else if (f == 9 && r.wire() == 0) hops = (int) r.varint();
            else r.skip();
        }
        if (num == 0) return;
        Node n = node(num);
        if (longName != null) n.longName = longName;
        if (shortName != null) n.shortName = shortName;
        if (lastHeard > 0) n.lastHeardSec = lastHeard;
        if (battery >= 0) n.battery = battery;
        if (channel >= 0) n.channel = channel;
        if (hops >= 0) n.hops = hops;
        if (hasSnr) n.snr = snr;
        if (pos != null) {
            if (pos.time == 0) pos.time = lastHeard;
            n.pos = pos;
            sink.position(n, pos, false);
        }
    }

    /** MeshPacket. Возвращает true, если что-то изменилось. */
    private boolean packet(Proto r, long nowMs) {
        int from = 0, channel = -1, port = -1, rssi = 0, hopStart = -1, hopLimit = -1;
        long rxTime = 0;
        float snr = 0;
        byte[] payload = null;
        while (r.more()) {
            int f = r.next();
            if (f == 1 && r.wire() == 5) from = r.fixed32();
            else if (f == 3 && r.wire() == 0) channel = (int) r.varint();
            else if (f == 4 && r.wire() == 2) {                              // decoded: Data
                Proto d = r.sub();
                while (d.more()) {
                    int g = d.next();
                    if (g == 1 && d.wire() == 0) port = (int) d.varint();
                    else if (g == 2 && d.wire() == 2) payload = d.bytes();
                    else d.skip();
                }
            } else if (f == 7 && r.wire() == 5) rxTime = r.fixed32() & 0xffffffffL;
            else if (f == 8 && r.wire() == 5) snr = r.flt();
            else if (f == 9 && r.wire() == 0) hopLimit = (int) r.varint();
            else if (f == 12 && r.wire() == 0) rssi = (int) r.varint();
            else if (f == 15 && r.wire() == 0) hopStart = (int) r.varint();
            else r.skip();
        }
        if (from == 0 || payload == null) return false;                     // зашифровано чужим ключом или пусто
        Node n = node(from);
        n.heardMs = nowMs;
        if (channel >= 0) n.channel = channel;
        if (rxTime > 0) { n.snr = snr; n.rssi = rssi; }
        if (hopStart >= 0 && hopLimit >= 0 && hopStart >= hopLimit) n.hops = hopStart - hopLimit;
        if (port == PORT_POSITION) {
            Pos p = position(new Proto(payload));
            if (p == null) return true;                                     // пустой ответ: узел без координат
            if (p.time == 0) p.time = rxTime > 0 ? rxTime : nowMs / 1000;
            n.pos = p;
            sink.position(n, p, true);
        } else if (port == PORT_NODEINFO) {                                 // User
            Proto u = new Proto(payload);
            while (u.more()) {
                int g = u.next();
                if (g == 2 && u.wire() == 2) n.longName = u.str();
                else if (g == 3 && u.wire() == 2) n.shortName = u.str();
                else u.skip();
            }
        } else if (port == PORT_TELEMETRY) {                                // Telemetry → device_metrics
            Proto t = new Proto(payload);
            while (t.more()) {
                if (t.next() == 2 && t.wire() == 2) { int b = deviceBattery(t.sub()); if (b >= 0) n.battery = b; }
                else t.skip();
            }
        }
        return true;
    }

    /** Position. null — координат нет (или 0,0). */
    static Pos position(Proto r) {
        Pos p = new Pos();
        boolean la = false, lo = false;
        while (r.more()) {
            int f = r.next();
            if (f == 1 && r.wire() == 5) { p.lat = r.fixed32() * 1e-7; la = true; }
            else if (f == 1 && r.wire() == 0) { p.lat = (int) r.varint() * 1e-7; la = true; }
            else if (f == 2 && r.wire() == 5) { p.lon = r.fixed32() * 1e-7; lo = true; }
            else if (f == 2 && r.wire() == 0) { p.lon = (int) r.varint() * 1e-7; lo = true; }
            else if (f == 3 && r.wire() == 0) p.alt = (int) r.varint();
            else if (f == 4 && r.wire() == 5) p.time = r.fixed32() & 0xffffffffL;
            else if (f == 23 && r.wire() == 0) p.precision = (int) r.varint();
            else r.skip();
        }
        if (!la || !lo || (p.lat == 0 && p.lon == 0)) return null;
        if (p.lat < -90 || p.lat > 90 || p.lon < -180 || p.lon > 180) return null;
        return p;
    }

    /** DeviceMetrics.battery_level; 101 у Meshtastic — питание от сети. */
    private static int deviceBattery(Proto r) {
        int b = -1;
        while (r.more()) { if (r.next() == 1 && r.wire() == 0) b = (int) r.varint(); else r.skip(); }
        return b;
    }

    /** Погрешность точки при урезанной точности канала, метры; 0 — полная точность. */
    static int precisionMeters(int bits) {
        if (bits <= 0 || bits >= 32) return 0;
        return (int) Math.round(23905787.0 / Math.pow(2, bits));
    }

    // --- запросы к узлу (ToRadio)

    /** ToRadio{want_config_id}: прислать настройки и базу узлов. */
    static byte[] wantConfig(int nonce) { return new Proto.W().varint(3, nonce & 0xffffffffL).done(); }

    /** ToRadio{packet}: попросить узел to прислать свою точку (Position с want_response). */
    static byte[] askPosition(int to, int channel, int packetId) {
        Proto.W data = new Proto.W().varint(1, PORT_POSITION).bytes(2, new byte[0]).varint(3, 1);
        Proto.W pkt = new Proto.W().fixed32(2, to).varint(3, channel).msg(4, data).fixed32(6, packetId).varint(9, 3);
        return new Proto.W().msg(1, pkt).done();
    }
}
