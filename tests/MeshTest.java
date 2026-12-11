// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 BergRU and contributors
package io.github.bergru.pestracker;

import java.util.ArrayList;

/** 0.1: разбор сообщений Meshtastic на компьютере (без телефона). Запуск — build.sh перед сборкой APK. Код выхода 0 = прошёл. */
public class MeshTest {
    static int fails;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "ок   " : "ОШИБКА ") + what);
        if (!ok) fails++;
    }

    static class Rec implements Mesh.Sink {
        final ArrayList<String> ev = new ArrayList<String>();
        public void position(Mesh.Node n, Mesh.Pos p, boolean live) { ev.add("pos " + n.id() + " " + live); }
        public void changed() { ev.add("changed"); }
        public void configDone() { ev.add("done"); }
        public void rebooted() { ev.add("rebooted"); }
    }

    static Proto.W pos(double lat, double lon, long time, int prec) {
        Proto.W w = new Proto.W().fixed32(1, (int) Math.round(lat * 1e7)).fixed32(2, (int) Math.round(lon * 1e7)).varint(3, 150);
        if (time > 0) w.fixed32(4, (int) time);
        if (prec > 0) w.varint(23, prec);
        return w;
    }

    public static void main(String[] a) {
        Rec rec = new Rec();
        Mesh m = new Mesh(rec);
        m.configId = 12345;
        int dog = 0xdeadbeef;   // номер больше 2^31: проверка беззнаковых чисел

        // my_info
        m.fromRadio(new Proto.W().msg(3, new Proto.W().varint(1, 0x11223344L)).done(), 1000);
        check(m.myNum == 0x11223344, "my_info: номер своего узла");

        // node_info из базы узла: имя, точка, батарея, канал
        Proto.W user = new Proto.W().str(1, "!deadbeef").str(2, "Рекс").str(3, "REX");
        Proto.W ni = new Proto.W().varint(1, dog & 0xffffffffL).msg(2, user).msg(3, pos(55.7512345, 37.6123456, 0, 0))
                .fixed32(5, 1796900000).msg(6, new Proto.W().varint(1, 87)).varint(7, 1).varint(9, 2);
        m.fromRadio(new Proto.W().msg(4, ni).done(), 2000);
        Mesh.Node n = m.nodes.get(dog);
        check(n != null && "Рекс".equals(n.name()) && "REX".equals(n.shortName), "node_info: имя");
        check(n != null && "!deadbeef".equals(n.id()), "номер узла в виде !deadbeef");
        check(n != null && n.pos != null && Math.abs(n.pos.lat - 55.7512345) < 1e-7 && Math.abs(n.pos.lon - 37.6123456) < 1e-7, "node_info: координаты");
        check(n != null && n.pos.time == 1796900000L, "node_info: время точки из last_heard, если своего нет");
        check(n != null && n.battery == 87 && n.channel == 1 && n.hops == 2, "node_info: батарея, канал, прыжки");
        check(rec.ev.contains("pos !deadbeef false"), "точка из базы узлов помечена как не живая");

        // живой пакет с точкой (POSITION_APP), время по GPS трекера, урезанная точность канала
        Proto.W data = new Proto.W().varint(1, Mesh.PORT_POSITION).msg(2, pos(55.76, 37.62, 1796900100L, 16));
        Proto.W pkt = new Proto.W().fixed32(1, dog).fixed32(2, -1).varint(3, 1).msg(4, data).fixed32(7, 1796900105)
                .fixed32(8, Float.floatToIntBits(6.5f)).varint(9, 1).varint(12, -97).varint(15, 3);
        rec.ev.clear();
        m.fromRadio(new Proto.W().msg(2, pkt).done(), 5000);
        check(rec.ev.contains("pos !deadbeef true"), "живая точка из эфира");
        check(Math.abs(n.pos.lat - 55.76) < 1e-7 && n.pos.time == 1796900100L, "живая точка: координаты и время GPS");
        check(n.pos.precision == 16 && Mesh.precisionMeters(16) == 365, "точность канала 16 бит ≈ 365 м");
        check(Mesh.precisionMeters(32) == 0 && Mesh.precisionMeters(0) == 0, "полная точность — без погрешности");
        check(n.rssi == -97 && Math.abs(n.snr - 6.5f) < 1e-6 && n.hops == 2, "RSSI, SNR и прыжки из пакета");
        check(n.heardMs == 5000, "время приёма по часам телефона");

        // точка без своего времени: берём время приёма узлом
        data = new Proto.W().varint(1, Mesh.PORT_POSITION).msg(2, pos(55.77, 37.63, 0, 0));
        pkt = new Proto.W().fixed32(1, dog).msg(4, data).fixed32(7, 1796900200);
        m.fromRadio(new Proto.W().msg(2, pkt).done(), 6000);
        check(n.pos.time == 1796900200L, "точка без времени — время приёма");

        // пустой Position (узел без GPS) не стирает старую точку
        data = new Proto.W().varint(1, Mesh.PORT_POSITION).bytes(2, new byte[0]);
        m.fromRadio(new Proto.W().msg(2, new Proto.W().fixed32(1, dog).msg(4, data)).done(), 7000);
        check(n.pos != null && Math.abs(n.pos.lat - 55.77) < 1e-7, "пустая точка не стирает прежнюю");

        // телеметрия: батарея
        Proto.W tel = new Proto.W().msg(2, new Proto.W().varint(1, 42));
        data = new Proto.W().varint(1, Mesh.PORT_TELEMETRY).msg(2, tel);
        m.fromRadio(new Proto.W().msg(2, new Proto.W().fixed32(1, dog).msg(4, data)).done(), 8000);
        check(n.battery == 42, "телеметрия: батарея");

        // зашифрованный чужим ключом пакет (нет decoded) — пропускаем
        int before = m.nodes.size();
        m.fromRadio(new Proto.W().msg(2, new Proto.W().fixed32(1, 0x01020304).bytes(5, new byte[]{1, 2, 3})).done(), 9000);
        check(m.nodes.size() == before, "зашифрованный пакет не создаёт узел");

        // конец настроек — только со своим номером запроса
        rec.ev.clear();
        m.fromRadio(new Proto.W().varint(7, 999).done(), 9000);
        check(!rec.ev.contains("done"), "чужой config_complete_id не считается");
        m.fromRadio(new Proto.W().varint(7, 12345).done(), 9000);
        check(rec.ev.contains("done"), "свой config_complete_id — настройки получены");

        // битое сообщение бросает исключение, а не зависает
        boolean threw = false;
        try { m.fromRadio(new byte[]{0x12, 0x7f, 0x01}, 9000); } catch (IllegalStateException e) { threw = true; }
        check(threw, "битая длина — исключение");

        // точка 0,0 — нет координат
        check(Mesh.position(new Proto(pos(0, 0, 0, 0).done())) == null, "0,0 — не точка");

        // сборка запросов: разбираем обратно своим же разборщиком
        Proto w = new Proto(Mesh.wantConfig(77));
        check(w.next() == 3 && w.varint() == 77, "ToRadio.want_config_id");
        Proto q = new Proto(Mesh.askPosition(dog, 1, 0x0a0b0c0d));
        check(q.next() == 1 && q.wire() == 2, "ToRadio.packet");
        Proto mp = q.sub();
        int to = 0, ch = -1, port = -1, wantResp = 0, hop = 0;
        while (mp.more()) {
            int f = mp.next();
            if (f == 2) to = mp.fixed32();
            else if (f == 3) ch = (int) mp.varint();
            else if (f == 4) {
                Proto d = mp.sub();
                while (d.more()) { int g = d.next(); if (g == 1) port = (int) d.varint(); else if (g == 3) wantResp = (int) d.varint(); else d.skip(); }
            } else if (f == 9) hop = (int) mp.varint();
            else mp.skip();
        }
        check(to == dog && ch == 1 && port == Mesh.PORT_POSITION && wantResp == 1 && hop == 3, "запрос точки: кому, канал, порт, want_response, прыжки");

        // много чужих узлов: список не растёт больше предела, собака и свой узел не вытесняются
        m.keep = dog;
        for (int i = 1; i <= Mesh.NODES_MAX + 50; i++) {
            Proto.W d2 = new Proto.W().varint(1, Mesh.PORT_TELEMETRY).msg(2, new Proto.W().msg(2, new Proto.W().varint(1, 50)));
            m.fromRadio(new Proto.W().msg(2, new Proto.W().fixed32(1, 0x70000000 + i).msg(4, d2)).done(), 10000 + i);
        }
        check(m.nodes.size() <= Mesh.NODES_MAX, "узлов не больше предела (" + m.nodes.size() + ")");
        check(m.nodes.containsKey(dog), "собака не вытеснена");
        check(m.nodes.containsKey(0x70000000 + Mesh.NODES_MAX + 50), "свежий узел на месте");

        System.out.println(fails == 0 ? "OK" : "ОШИБКИ: " + fails);
        System.exit(fails == 0 ? 0 : 1);
    }
}
