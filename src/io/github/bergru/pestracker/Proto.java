// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 BergRU and contributors
package io.github.bergru.pestracker;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 0.1: самый маленький разбор и сборка protobuf — ровно то, что нужно для сообщений Meshtastic в этом приложении.
 *  Номера полей — из открытого описания протокола Meshtastic; сами .proto сюда не копируются. */
final class Proto {
    final byte[] b;
    int p;
    final int end;
    int tag;

    Proto(byte[] b) { this(b, 0, b.length); }

    Proto(byte[] b, int off, int len) {
        if (off < 0 || len < 0 || off + len > b.length) throw new IllegalArgumentException("bounds");
        this.b = b; this.p = off; this.end = off + len;
    }

    boolean more() { return p < end; }

    /** Читает ключ поля, возвращает номер поля. */
    int next() { tag = (int) varint(); return tag >>> 3; }

    int wire() { return tag & 7; }

    long varint() {
        long r = 0;
        int s = 0;
        while (true) {
            if (p >= end) throw new IllegalStateException("protobuf: обрыв varint");
            int c = b[p++] & 0xff;
            r |= (long) (c & 0x7f) << s;
            if ((c & 0x80) == 0) return r;
            s += 7;
            if (s > 63) throw new IllegalStateException("protobuf: длинный varint");
        }
    }

    int fixed32() {
        need(4);
        int v = (b[p] & 0xff) | ((b[p + 1] & 0xff) << 8) | ((b[p + 2] & 0xff) << 16) | ((b[p + 3] & 0xff) << 24);
        p += 4;
        return v;
    }

    float flt() { return Float.intBitsToFloat(fixed32()); }

    Proto sub() {
        int n = len();
        Proto s = new Proto(b, p, n);
        p += n;
        return s;
    }

    byte[] bytes() {
        int n = len();
        byte[] r = Arrays.copyOfRange(b, p, p + n);
        p += n;
        return r;
    }

    String str() { return new String(bytes(), StandardCharsets.UTF_8); }

    void skip() {
        switch (wire()) {
            case 0: varint(); break;
            case 1: need(8); p += 8; break;
            case 2: { int n = len(); p += n; break; }
            case 5: need(4); p += 4; break;
            default: throw new IllegalStateException("protobuf: тип поля " + wire());
        }
    }

    private int len() {
        long n = varint();
        if (n < 0 || n > end - p) throw new IllegalStateException("protobuf: длина за краем");
        return (int) n;
    }

    private void need(int n) { if (end - p < n) throw new IllegalStateException("protobuf: обрыв"); }

    /** Сборка сообщения. */
    static final class W {
        final ByteArrayOutputStream o = new ByteArrayOutputStream();

        W varint(int field, long v) { key(field, 0); raw(v); return this; }

        W fixed32(int field, int v) {
            key(field, 5);
            o.write(v & 0xff); o.write((v >>> 8) & 0xff); o.write((v >>> 16) & 0xff); o.write((v >>> 24) & 0xff);
            return this;
        }

        W bytes(int field, byte[] d) { key(field, 2); raw(d.length); o.write(d, 0, d.length); return this; }

        W msg(int field, W m) { return bytes(field, m.done()); }

        W str(int field, String s) { return bytes(field, s.getBytes(StandardCharsets.UTF_8)); }

        byte[] done() { return o.toByteArray(); }

        private void key(int field, int wire) { raw(((long) field << 3) | wire); }

        private void raw(long v) {
            while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7f) | 0x80)); v >>>= 7; }
            o.write((int) v);
        }
    }
}
