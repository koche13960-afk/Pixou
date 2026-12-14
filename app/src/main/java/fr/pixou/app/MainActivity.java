package fr.pixou.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.google.android.gms.nearby.Nearby;
import com.google.android.gms.nearby.connection.AdvertisingOptions;
import com.google.android.gms.nearby.connection.ConnectionInfo;
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback;
import com.google.android.gms.nearby.connection.ConnectionResolution;
import com.google.android.gms.nearby.connection.ConnectionsClient;
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo;
import com.google.android.gms.nearby.connection.DiscoveryOptions;
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback;
import com.google.android.gms.nearby.connection.Payload;
import com.google.android.gms.nearby.connection.PayloadCallback;
import com.google.android.gms.nearby.connection.PayloadTransferUpdate;
import com.google.android.gms.nearby.connection.Strategy;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;

import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pixou : le jeu (assets/index.html) tourne dans une WebView.
 * - Podomètre (TYPE_STEP_COUNTER) : compte les pas toute la journée, même appli fermée.
 * - Copains : Nearby Connections (Bluetooth + Wi-Fi) pour trouver les téléphones proches,
 *   sans internet, et échanger des messages avec le jeu de l'autre.
 */
public class MainActivity extends Activity implements SensorEventListener {

    private static final int REQ_STEPS = 7;
    private static final int REQ_NEARBY = 8;
    private static final String SERVICE_ID = "fr.pixou.app";

    private WebView web;
    private SensorManager sensors;
    private Sensor stepCounter;
    private volatile long totalSteps = -1;

    private ConnectionsClient nearby;
    private String myName = "Pixou|0";
    private String myToken = "0";
    private String peerId = null;
    private final Map<String, String> endpointNames = new HashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#E04F47"));
        getWindow().setNavigationBarColor(Color.parseColor("#FFD75E"));

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "PixouAndroid");

        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        stepCounter = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);

        web.loadUrl("file:///android_asset/index.html");
        if (!stepsGranted()) {
            requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_STEPS);
        }
    }

    /* ---------- Permissions ---------- */

    private boolean has(String perm) {
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean stepsGranted() {
        return has(Manifest.permission.ACTIVITY_RECOGNITION);
    }

    private String[] nearbyPerms() {
        List<String> l = new ArrayList<>();
        l.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        l.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 31) {
            l.add(Manifest.permission.BLUETOOTH_SCAN);
            l.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            l.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            l.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        }
        return l.toArray(new String[0]);
    }

    private boolean nearbyGranted() {
        for (String p : nearbyPerms()) if (!has(p)) return false;
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_STEPS && stepsGranted()) listenSteps();
        if (code == REQ_NEARBY) {
            if (nearbyGranted()) startNearby();
            else sendNearby("error", "perm");
        }
    }

    /* ---------- Podomètre ---------- */

    private void listenSteps() {
        if (stepCounter != null && stepsGranted()) {
            sensors.registerListener(this, stepCounter, SensorManager.SENSOR_DELAY_NORMAL);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        listenSteps();
        web.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sensors != null) sensors.unregisterListener(this);
        web.onPause();
    }

    @Override
    protected void onDestroy() {
        stopNearby();
        super.onDestroy();
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        totalSteps = (long) e.values[0];
        final long t = totalSteps;
        web.post(() -> web.evaluateJavascript("window.onRealSteps&&window.onRealSteps(" + t + ")", null));
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    /* ---------- Copains à proximité ---------- */

    private void sendNearby(String event, String data) {
        final String js = "window.onNearby&&window.onNearby(" + JSONObject.quote(event) + "," + JSONObject.quote(data) + ")";
        web.post(() -> web.evaluateJavascript(js, null));
    }

    private static String tokenOf(String endpointName) {
        int i = endpointName.lastIndexOf('|');
        return i >= 0 ? endpointName.substring(i + 1) : endpointName;
    }

    private static String nameOf(String endpointName) {
        int i = endpointName.lastIndexOf('|');
        return i >= 0 ? endpointName.substring(0, i) : endpointName;
    }

    private void beginNearby(String name) {
        myName = name;
        myToken = tokenOf(name);
        if (!nearbyGranted()) {
            requestPermissions(nearbyPerms(), REQ_NEARBY);
            return;
        }
        startNearby();
    }

    private void startNearby() {
        stopNearby();
        nearby = Nearby.getConnectionsClient(this);
        AdvertisingOptions ao = new AdvertisingOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build();
        nearby.startAdvertising(myName, SERVICE_ID, lifecycle, ao)
                .addOnFailureListener(e -> sendNearby("error", "adv"));
        DiscoveryOptions dopt = new DiscoveryOptions.Builder().setStrategy(Strategy.P2P_POINT_TO_POINT).build();
        nearby.startDiscovery(SERVICE_ID, discovery, dopt)
                .addOnFailureListener(e -> sendNearby("error", "disc"));
        sendNearby("searching", "");
    }

    private void stopNearby() {
        if (nearby != null) {
            nearby.stopAdvertising();
            nearby.stopDiscovery();
            nearby.stopAllEndpoints();
        }
        peerId = null;
        endpointNames.clear();
    }

    private final EndpointDiscoveryCallback discovery = new EndpointDiscoveryCallback() {
        @Override
        public void onEndpointFound(String id, DiscoveredEndpointInfo info) {
            // Un seul des deux téléphones demande la connexion (le plus petit jeton).
            if (peerId == null && myToken.compareTo(tokenOf(info.getEndpointName())) < 0) {
                nearby.requestConnection(myName, id, lifecycle);
            }
        }

        @Override
        public void onEndpointLost(String id) { }
    };

    private final ConnectionLifecycleCallback lifecycle = new ConnectionLifecycleCallback() {
        @Override
        public void onConnectionInitiated(String id, ConnectionInfo info) {
            endpointNames.put(id, info.getEndpointName());
            nearby.acceptConnection(id, payloads);
        }

        @Override
        public void onConnectionResult(String id, ConnectionResolution result) {
            if (!result.getStatus().isSuccess() || peerId != null) return;
            peerId = id;
            nearby.stopAdvertising();
            nearby.stopDiscovery();
            String other = endpointNames.containsKey(id) ? endpointNames.get(id) : "Copain|z";
            try {
                JSONObject o = new JSONObject();
                o.put("name", nameOf(other));
                o.put("host", myToken.compareTo(tokenOf(other)) < 0);
                sendNearby("connected", o.toString());
            } catch (Exception ignored) {
                sendNearby("connected", "{}");
            }
        }

        @Override
        public void onDisconnected(String id) {
            if (id.equals(peerId)) {
                peerId = null;
                sendNearby("disconnected", "");
            }
        }
    };

    private final PayloadCallback payloads = new PayloadCallback() {
        @Override
        public void onPayloadReceived(String id, Payload p) {
            if (p.getType() == Payload.Type.BYTES && p.asBytes() != null) {
                sendNearby("msg", new String(p.asBytes(), StandardCharsets.UTF_8));
            }
        }

        @Override
        public void onPayloadTransferUpdate(String id, PayloadTransferUpdate update) { }
    };

    private void sendQr(String value) {
        final String js = "window.onQrScanned&&window.onQrScanned(" + JSONObject.quote(value == null ? "" : value) + ")";
        web.post(() -> web.evaluateJavascript(js, null));
    }

    /* ---------- Retour ---------- */

    private void closeApp() {
        super.onBackPressed();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack?window.onBack():false", v -> {
            if (!"true".equals(v)) closeApp();
        });
    }

    /** Fonctions appelées par le jeu (window.PixouAndroid). */
    class Bridge {
        @JavascriptInterface public long getTotalSteps() { return totalSteps; }
        @JavascriptInterface public boolean hasSensor() { return stepCounter != null; }
        @JavascriptInterface public boolean hasPermission() { return stepsGranted(); }
        @JavascriptInterface public void requestPermission() {
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_STEPS));
        }

        @JavascriptInterface public void nearbyStart(String name) { runOnUiThread(() -> beginNearby(name)); }
        @JavascriptInterface public void nearbyStop() { runOnUiThread(MainActivity.this::stopNearby); }
        @JavascriptInterface public void nearbySend(String json) {
            runOnUiThread(() -> {
                if (nearby != null && peerId != null) {
                    nearby.sendPayload(peerId, Payload.fromBytes(json.getBytes(StandardCharsets.UTF_8)));
                }
            });
        }

        /** Scanner de QR code de Google (aucune autorisation caméra nécessaire). */
        @JavascriptInterface public void scanQr() {
            runOnUiThread(() -> {
                GmsBarcodeScannerOptions o = new GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(Barcode.FORMAT_QR_CODE).build();
                GmsBarcodeScanning.getClient(MainActivity.this, o).startScan()
                        .addOnSuccessListener(b -> sendQr(b.getRawValue()))
                        .addOnFailureListener(e -> sendQr(""));
            });
        }

        @JavascriptInterface
        public boolean savePhoto(String dataUrl) {
            try {
                byte[] bytes = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, "pixou-" + System.currentTimeMillis() + ".png");
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Pixou");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri == null) return false;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(bytes);
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }
    }
}
