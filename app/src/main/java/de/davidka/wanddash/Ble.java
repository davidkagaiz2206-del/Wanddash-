package de.davidka.wanddash;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Direct Bluetooth LE control for Govee lights without WiFi (e.g. H617C). */
@SuppressLint("MissingPermission")
public class Ble {
    static final UUID SERVICE = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d1910");
    static final UUID WRITE = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b11");
    static final UUID NOTIFY = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b10");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context ctx;
    private final Map<String, Conn> conns = new HashMap<>();
    private final ScheduledExecutorService keepAlive = Executors.newSingleThreadScheduledExecutor();

    public Ble(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        keepAlive.scheduleWithFixedDelay(() -> {
            Conn[] all;
            synchronized (conns) { all = conns.values().toArray(new Conn[0]); }
            for (Conn c : all) if (c.ready) { try { c.write(pkt(0xAA, 0x01)); } catch (Exception ignored) {} }
        }, 2, 2, TimeUnit.SECONDS);
    }

    private BluetoothAdapter adapter() throws Exception {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null) throw new Exception("Kein Bluetooth auf dem Gerät");
        if (!a.isEnabled()) throw new Exception("Bluetooth am Tablet ist aus");
        return a;
    }

    static byte[] pkt(int... head) {
        byte[] p = new byte[20];
        for (int i = 0; i < head.length && i < 19; i++) p[i] = (byte) head[i];
        byte x = 0;
        for (int i = 0; i < 19; i++) x ^= p[i];
        p[19] = x;
        return p;
    }

    public JSONArray scan(int ms) throws Exception {
        BluetoothLeScanner sc = adapter().getBluetoothLeScanner();
        if (sc == null) throw new Exception("Bluetooth Scan nicht verfügbar");
        Map<String, JSONObject> found = new LinkedHashMap<>();
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                String name = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
                if (name == null) name = r.getDevice().getName();
                if (name == null) return;
                String low = name.toLowerCase();
                if (!(low.startsWith("ihoment") || low.startsWith("govee") || low.startsWith("gbk") || low.startsWith("minger") || low.matches(".*h6[0-9a-z]{3}.*"))) return;
                try {
                    JSONObject o = new JSONObject();
                    o.put("mac", r.getDevice().getAddress());
                    o.put("name", name);
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("(H[0-9][0-9A-Z]{3})", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(name);
                    o.put("model", mm.find() ? mm.group(1).toUpperCase() : "");
                    o.put("rssi", r.getRssi());
                    synchronized (found) { found.put(r.getDevice().getAddress(), o); }
                } catch (Exception ignored) {}
            }
        };
        ScanSettings set = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        sc.startScan(null, set, cb);
        Thread.sleep(ms);
        sc.stopScan(cb);
        JSONArray out = new JSONArray();
        synchronized (found) { for (JSONObject o : found.values()) out.put(o); }
        return out;
    }

    private Conn conn(String mac) throws Exception {
        Conn c;
        synchronized (conns) {
            c = conns.get(mac);
            if (c == null || c.dead) { c = new Conn(); conns.put(mac, c); }
        }
        c.ensure(adapter().getRemoteDevice(mac));
        return c;
    }

    public void power(String mac, boolean on) throws Exception {
        Conn c = conn(mac);
        c.write(pkt(0x33, 0x01, on ? 1 : 0));
        c.on = on;
    }

    public void brightness(String mac, int pct) throws Exception {
        pct = Math.max(1, Math.min(100, pct));
        Conn c = conn(mac);
        c.write(pkt(0x33, 0x04, pct));
        c.bri = pct;
    }

    public void color(String mac, int rgb) throws Exception {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        Conn c = conn(mac);
        // segmented RGBIC format (all segments), then the classic format for older models
        c.write(pkt(0x33, 0x05, 0x15, 0x01, r, g, b, 0, 0, 0, 0, 0, 0xFF, 0x7F));
        c.write(pkt(0x33, 0x05, 0x02, r, g, b));
    }

    public JSONObject state(String mac) throws Exception {
        Conn c = conn(mac);
        c.write(pkt(0xAA, 0x01));
        c.write(pkt(0xAA, 0x04));
        Thread.sleep(700);
        JSONObject o = new JSONObject();
        if (c.on != null) o.put("on", c.on);
        if (c.bri != null) o.put("bri", c.bri);
        return o;
    }

    private class Conn extends BluetoothGattCallback {
        BluetoothGatt gatt;
        BluetoothGattCharacteristic wr;
        volatile boolean ready, dead;
        volatile Boolean on;
        volatile Integer bri;
        CountDownLatch latch;
        final Semaphore op = new Semaphore(1);

        synchronized void ensure(BluetoothDevice dev) throws Exception {
            if (ready && gatt != null) return;
            if (gatt != null) { try { gatt.close(); } catch (Exception ignored) {} }
            latch = new CountDownLatch(1);
            if (Build.VERSION.SDK_INT >= 23) gatt = dev.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE);
            else gatt = dev.connectGatt(ctx, false, this);
            if (!latch.await(12, TimeUnit.SECONDS) || !ready) {
                try { gatt.close(); } catch (Exception ignored) {}
                gatt = null;
                throw new Exception("LED per Bluetooth nicht erreichbar (zu weit weg oder Handy verbunden?)");
            }
        }

        void write(byte[] data) throws Exception {
            if (!ready || gatt == null) throw new Exception("Bluetooth getrennt");
            op.tryAcquire(2, TimeUnit.SECONDS);
            wr.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            wr.setValue(data);
            if (!gatt.writeCharacteristic(wr)) { op.release(); throw new Exception("Bluetooth Schreibfehler"); }
            Thread.sleep(40);
        }

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                g.discoverServices();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                ready = false;
                dead = true;
                try { g.close(); } catch (Exception ignored) {}
                if (latch != null) latch.countDown();
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService s = g.getService(SERVICE);
            if (s == null) { latch.countDown(); return; }
            wr = s.getCharacteristic(WRITE);
            BluetoothGattCharacteristic nt = s.getCharacteristic(NOTIFY);
            if (wr == null) { latch.countDown(); return; }
            if (nt != null) {
                g.setCharacteristicNotification(nt, true);
                BluetoothGattDescriptor d = nt.getDescriptor(CCCD);
                if (d != null) {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    if (g.writeDescriptor(d)) return;
                }
            }
            ready = true;
            latch.countDown();
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            ready = true;
            latch.countDown();
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            op.release();
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            parse(c.getValue());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            parse(v);
        }

        void parse(byte[] v) {
            if (v == null || v.length < 3 || (v[0] & 255) != 0xAA) return;
            if (v[1] == 0x01) on = v[2] != 0;
            else if (v[1] == 0x04) bri = v[2] & 255;
        }
    }
}
