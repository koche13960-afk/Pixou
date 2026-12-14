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
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;

/**
 * Pixou : le jeu (assets/index.html) tourne dans une WebView.
 * Le podomètre du téléphone (TYPE_STEP_COUNTER) compte les pas toute la journée,
 * même appli fermée ; à chaque ouverture, le jeu récupère le total et crédite la différence.
 */
public class MainActivity extends Activity implements SensorEventListener {

    private static final int REQ_STEPS = 7;
    private WebView web;
    private SensorManager sensors;
    private Sensor stepCounter;
    private volatile long totalSteps = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#E04F47"));
        getWindow().setNavigationBarColor(Color.parseColor("#FFD75E"));

        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // sauvegarde du jeu (localStorage)
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "PixouAndroid");

        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        stepCounter = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);

        web.loadUrl("file:///android_asset/index.html");
        askPermission();
    }

    private boolean granted() {
        return checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermission() {
        if (!granted()) requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, REQ_STEPS);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_STEPS && granted()) listen();
        refreshPage();
    }

    private void listen() {
        if (stepCounter != null && granted()) {
            sensors.registerListener(this, stepCounter, SensorManager.SENSOR_DELAY_NORMAL);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        listen();
        web.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sensors != null) sensors.unregisterListener(this);
        web.onPause();
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        totalSteps = (long) e.values[0];
        sendSteps();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    private void sendSteps() {
        final long t = totalSteps;
        web.post(() -> web.evaluateJavascript("window.onRealSteps&&window.onRealSteps(" + t + ")", null));
    }

    private void refreshPage() {
        web.post(() -> web.evaluateJavascript("typeof ui==='function'||0", null));
    }

    private void closeApp() {
        super.onBackPressed();
    }

    @Override
    public void onBackPressed() {
        // Le bouton retour ferme d'abord les menus et les mini-jeux.
        web.evaluateJavascript("window.onBack?window.onBack():false", v -> {
            if (!"true".equals(v)) closeApp();
        });
    }

    /** Fonctions appelées par le jeu (window.PixouAndroid). */
    class Bridge {
        @JavascriptInterface public long getTotalSteps() { return totalSteps; }
        @JavascriptInterface public boolean hasSensor() { return stepCounter != null; }
        @JavascriptInterface public boolean hasPermission() { return granted(); }
        @JavascriptInterface public void requestPermission() { runOnUiThread(MainActivity.this::askPermission); }

        /** Enregistre une photo du studio dans Images/Pixou. */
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
