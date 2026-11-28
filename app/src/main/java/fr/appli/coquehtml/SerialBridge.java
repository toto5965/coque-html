package fr.appli.coquehtml;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pont USB-série : permet à une page HTML d'utiliser l'API Web Serial (navigator.serial)
 * avec une carte branchée directement sur la tablette (USB Host / OTG).
 *
 * Côté Java : ce fichier (accès USB, autorisations, lecture/écriture).
 * Côté page   : l'émulation de navigator.serial est dans assets/hook.js (objet AndroidSerial).
 *
 * Rien ici ne touche au réseau.
 */
public class SerialBridge {

    private static final String TAG = "CoqueSerial";
    private static final String ACTION_PERM = "fr.appli.coquehtml.USB_PERMISSION";
    private static final int CHUNK = 48 * 1024;   // taille max d'un envoi vers la page (octets bruts)
    private static final int FLUSH_MS = 12;       // les octets reçus sont regroupés avant envoi à la page

    private interface PermCb { void done(boolean ok); }

    /** Un port ouvert. */
    private static class Conn {
        UsbSerialPort port;
        SerialInputOutputManager io;
        final ByteArrayOutputStream rx = new ByteArrayOutputStream();
        boolean flushPending;               // protégé par synchronized (rx)
        volatile boolean closed;
    }

    private final Activity act;
    private final WebView web;
    private final UsbManager usb;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<Integer, Conn> conns = new ConcurrentHashMap<>();
    private final Map<Integer, List<PermCb>> waiters = new HashMap<>();   // thread principal uniquement
    private boolean registered;

    SerialBridge(Activity act, WebView web) {
        this.act = act;
        this.web = web;
        this.usb = (UsbManager) act.getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PERM);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) act.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else act.registerReceiver(receiver, f);
        registered = true;
    }

    // ------------------------------------------------------------------ cycle de vie

    /** Ferme tous les ports (changement de page, fermeture de l'appli). */
    void closeAll() {
        for (Integer id : new ArrayList<>(conns.keySet())) closeConn(id);
    }

    void destroy() {
        closeAll();
        if (registered) {
            try { act.unregisterReceiver(receiver); } catch (Exception e) { /* ignore */ }
            registered = false;
        }
    }

    // ------------------------------------------------------------------ événements système USB

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent i) {
            String a = i.getAction();
            UsbDevice d = deviceOf(i);
            if (a == null || d == null) return;
            int id = d.getDeviceId();
            if (ACTION_PERM.equals(a)) {
                boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                List<PermCb> l = waiters.remove(id);
                if (l != null) for (PermCb cb : l) cb.done(ok);
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)) {
                if (driverFor(d) != null) evalNow("window.__ser&&window.__ser.attached(" + infoJson(d) + ")");
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                Conn c = conns.get(id);
                if (c != null) { flush(id, c); closeConn(id); }
                evalNow("window.__ser&&window.__ser.detached(" + id + ")");
            }
        }
    };

    @SuppressWarnings("deprecation")
    private static UsbDevice deviceOf(Intent i) {
        return Build.VERSION.SDK_INT >= 33
                ? i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                : i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    // ------------------------------------------------------------------ recherche des cartes

    private static boolean hasCdc(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            int c = d.getInterface(i).getInterfaceClass();
            if (c == UsbConstants.USB_CLASS_COMM || c == UsbConstants.USB_CLASS_CDC_DATA) return true;
        }
        return false;
    }

    /** Pilote adapté, ou null si ce périphérique n'est pas un convertisseur / port série. */
    private UsbSerialDriver driverFor(UsbDevice d) {
        UsbSerialDriver drv = UsbSerialProber.getDefaultProber().probeDevice(d);
        if (drv == null && hasCdc(d)) drv = new CdcAcmSerialDriver(d);   // USB natif (ESP32-S2...) d'identifiant inconnu
        return drv;
    }

    private List<UsbSerialDriver> drivers() {
        List<UsbSerialDriver> out = new ArrayList<>();
        for (UsbDevice d : usb.getDeviceList().values()) {
            UsbSerialDriver x = driverFor(d);
            if (x != null) out.add(x);
        }
        return out;
    }

    private UsbSerialDriver find(int id) {
        for (UsbSerialDriver x : drivers()) if (x.getDevice().getDeviceId() == id) return x;
        return null;
    }

    private static String infoJson(UsbDevice d) {
        try {
            JSONObject o = new JSONObject();
            o.put("id", d.getDeviceId());
            o.put("vid", d.getVendorId());
            o.put("pid", d.getProductId());
            String n = null;
            try { n = d.getProductName(); } catch (Exception e) { /* ignore */ }
            o.put("name", n == null ? "" : n);
            return o.toString();
        } catch (JSONException e) {
            return "null";
        }
    }

    // ------------------------------------------------------------------ appels vers la page

    private void evalNow(String code) { web.evaluateJavascript(code, null); }   // thread principal

    private void js(final String code) { ui.post(() -> evalNow(code)); }

    // ------------------------------------------------------------------ autorisation USB

    /** À appeler depuis le thread principal. */
    private void ensurePermission(UsbDevice d, PermCb cb) {
        if (usb.hasPermission(d)) { cb.done(true); return; }
        int id = d.getDeviceId();
        List<PermCb> l = waiters.get(id);
        if (l != null) { l.add(cb); return; }
        l = new ArrayList<>();
        l.add(cb);
        waiters.put(id, l);
        Intent i = new Intent(ACTION_PERM).setPackage(act.getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        usb.requestPermission(d, PendingIntent.getBroadcast(act, 0, i, flags));
    }

    // ------------------------------------------------------------------ API appelée par la page (hook.js)

    /** Liste des cartes branchées : [{id, vid, pid, name}, ...]. */
    @JavascriptInterface
    public String list() {
        try {
            JSONArray a = new JSONArray();
            for (UsbSerialDriver x : drivers()) a.put(new JSONObject(infoJson(x.getDevice())));
            return a.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    /** requestPort() : choisit une carte (liste si plusieurs), obtient l'autorisation USB, répond par picked(). */
    @JavascriptInterface
    public void request(final int req) {
        ui.post(() -> {
            final List<UsbSerialDriver> ds = drivers();
            if (ds.isEmpty()) { picked(req, null); return; }
            if (ds.size() == 1) { choose(req, ds.get(0).getDevice()); return; }
            String[] names = new String[ds.size()];
            for (int i = 0; i < names.length; i++) {
                UsbDevice d = ds.get(i).getDevice();
                String n = null;
                try { n = d.getProductName(); } catch (Exception e) { /* ignore */ }
                names[i] = String.format("%s  (%04X:%04X)", n == null || n.isEmpty() ? "Carte USB" : n, d.getVendorId(), d.getProductId());
            }
            new AlertDialog.Builder(act)
                    .setTitle("Choisir la carte")
                    .setItems(names, (dlg, which) -> choose(req, ds.get(which).getDevice()))
                    .setOnCancelListener(dlg -> picked(req, null))
                    .show();
        });
    }

    private void choose(final int req, final UsbDevice d) {
        ensurePermission(d, ok -> picked(req, ok ? d : null));
    }

    private void picked(int req, UsbDevice d) {
        evalNow("window.__ser&&window.__ser.picked(" + req + "," + (d == null ? "null" : infoJson(d)) + ")");
    }

    /** open() : ouvre le port ; la réponse arrive par opened(req, message) (message vide = succès). */
    @JavascriptInterface
    public void open(final int req, final int id, final int baud, final int dataBits, final int stopBits,
                     final String parity, final String flow) {
        ui.post(() -> {
            final UsbSerialDriver drv = find(id);
            if (drv == null) { opened(req, "Carte absente."); return; }
            if (conns.containsKey(id)) { opened(req, "Le port est déjà ouvert."); return; }
            ensurePermission(drv.getDevice(), ok -> {
                if (!ok) { opened(req, "Autorisation USB refusée."); return; }
                new Thread(() -> doOpen(req, id, drv, baud, dataBits, stopBits, parity, flow), "CoqueSerialOpen").start();
            });
        });
    }

    private void doOpen(int req, final int id, UsbSerialDriver drv, int baud, int dataBits, int stopBits,
                        String parity, String flow) {
        UsbDeviceConnection cx = usb.openDevice(drv.getDevice());
        if (cx == null) { js("window.__ser&&window.__ser.opened(" + req + "," + JSONObject.quote("Ouverture USB impossible.") + ")"); return; }
        UsbSerialPort p = drv.getPorts().get(0);
        try {
            p.open(cx);
            int sb = stopBits == 2 ? UsbSerialPort.STOPBITS_2 : UsbSerialPort.STOPBITS_1;
            int par = "even".equals(parity) ? UsbSerialPort.PARITY_EVEN
                    : "odd".equals(parity) ? UsbSerialPort.PARITY_ODD : UsbSerialPort.PARITY_NONE;
            p.setParameters(baud, dataBits, sb, par);
            if ("hardware".equals(flow)) {
                try { p.setFlowControl(UsbSerialPort.FlowControl.RTS_CTS); } catch (Throwable t) { /* non géré par ce pilote */ }
            }
        } catch (Exception e) {
            try { p.close(); } catch (Exception x) { /* ignore */ }
            try { cx.close(); } catch (Exception x) { /* ignore */ }
            Log.e(TAG, "open", e);
            js("window.__ser&&window.__ser.opened(" + req + "," + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
            return;
        }
        final Conn c = new Conn();
        c.port = p;
        c.io = new SerialInputOutputManager(p, new SerialInputOutputManager.Listener() {
            @Override public void onNewData(byte[] data) { push(id, c, data); }
            @Override public void onRunError(Exception e) { fail(id, c, e); }
        });
        conns.put(id, c);
        js("window.__ser&&window.__ser.opened(" + req + ",\"\")");   // posté avant le premier envoi de données
        c.io.start();
    }

    private void opened(int req, String msg) {
        evalNow("window.__ser&&window.__ser.opened(" + req + "," + JSONObject.quote(msg) + ")");
    }

    /** Écriture synchrone (courte). Retourne "" si tout va bien, sinon le message d'erreur. */
    @JavascriptInterface
    public String write(int id, String b64) {
        Conn c = conns.get(id);
        if (c == null || c.closed) return "Port fermé.";
        try {
            c.port.write(Base64.decode(b64, Base64.DEFAULT), 2000);
            return "";
        } catch (Exception e) {
            return e.getMessage() == null ? "Erreur d'écriture." : e.getMessage();
        }
    }

    /** Lignes DTR / RTS. Retourne "" si OK. */
    @JavascriptInterface
    public String signals(int id, boolean dtr, boolean rts) {
        Conn c = conns.get(id);
        if (c == null || c.closed) return "Port fermé.";
        try {
            c.port.setDTR(dtr);
            c.port.setRTS(rts);
            return "";
        } catch (Exception e) {
            return e.getMessage() == null ? "Lignes DTR/RTS non gérées par ce convertisseur." : e.getMessage();
        }
    }

    @JavascriptInterface
    public void close(int id) { closeConn(id); }

    // ------------------------------------------------------------------ lecture

    /** Thread de lecture : on accumule, puis un envoi groupé toutes les FLUSH_MS ms. */
    private void push(final int id, final Conn c, byte[] data) {
        synchronized (c.rx) {
            c.rx.write(data, 0, data.length);
            if (!c.flushPending) {
                c.flushPending = true;
                ui.postDelayed(() -> flush(id, c), FLUSH_MS);
            }
        }
    }

    /** Thread principal. */
    private void flush(int id, Conn c) {
        byte[] b;
        synchronized (c.rx) {
            b = c.rx.toByteArray();
            c.rx.reset();
            c.flushPending = false;
        }
        if (b.length == 0 || c.closed) return;
        for (int p = 0; p < b.length; p += CHUNK) {
            int n = Math.min(CHUNK, b.length - p);
            evalNow("window.__ser&&window.__ser.rx(" + id + ",\"" + Base64.encodeToString(b, p, n, Base64.NO_WRAP) + "\")");
        }
    }

    /** Erreur de lecture (carte débranchée, par exemple). */
    private void fail(final int id, final Conn c, final Exception e) {
        ui.post(() -> {
            if (c.closed) return;
            flush(id, c);
            closeConn(id);
            evalNow("window.__ser&&window.__ser.lost(" + id + "," + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
        });
    }

    private void closeConn(int id) {
        Conn c = conns.remove(id);
        if (c == null) return;
        c.closed = true;
        try { if (c.io != null) c.io.stop(); } catch (Exception e) { /* ignore */ }
        try { c.port.close(); } catch (Exception e) { /* ignore */ }
    }
}
