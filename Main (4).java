package com.apkstudio.shell;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class Main extends Activity {
    static final int REQ_FILE = 11, REQ_NOTIF = 12, REQ_MEDIA = 13, REQ_GEO = 14;
    static final String CHANNEL = "apk_alerts";
    static final String NOTIF_PERMISSION = "android.permission.POST_NOTIFICATIONS";

    WebView web;
    ValueCallback<Uri[]> picker;
    boolean keep = false;
    int nid = 100;
    OutputStream saveOut;
    String saveName;
    Uri saveUri;
    File saveFile;
    String saveMime;
    Uri pendingInstall;
    PermissionRequest mediaRequest;
    GeolocationPermissions.Callback geoCallback;
    String geoOrigin;
    TextToSpeech tts;
    boolean ttsReady;
    final List<String[]> ttsQueue = new ArrayList<>();

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web, new ViewGroup.LayoutParams(-1, -1));

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        try {
            s.setAllowFileAccessFromFileURLs(true);
            s.setAllowUniversalAccessFromFileURLs(true);
        } catch (Throwable ignored) { }

        web.addJavascriptInterface(new Bridge(), "ApkShell");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript("(function(){window.__apkDl=window.__apkDl||{};if(window.__apkDlHook)return;window.__apkDlHook=1;"
                    + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;"
                    + "if(a&&a.href)window.__apkDl[a.href]=a.getAttribute('download')||''},true)})()", null);
                v.evaluateJavascript(POLYFILL, null);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                if (url.startsWith("file:") || url.startsWith("http:") || url.startsWith("https:")) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picker != null) picker.onReceiveValue(null);
                picker = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (Exception e) {
                    picker = null;
                    return false;
                }
                return true;
            }

            // camera and microphone, only for the app's own files
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> askMedia(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (mediaRequest == request) mediaRequest = null;
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (origin == null || !origin.startsWith("file:")) {
                    callback.invoke(origin, false, false);
                    return;
                }
                if (hasLocation()) {
                    callback.invoke(origin, true, false);
                    return;
                }
                if (geoCallback != null) geoCallback.invoke(geoOrigin, false, false);
                geoCallback = callback;
                geoOrigin = origin;
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_GEO);
            }
        });

        web.setDownloadListener((url, ua, cd, mime, len) -> handleDownload(url, ua, cd, mime));

        createChannel();
        web.loadUrl("file:///android_asset/www/index.html");
    }

    // ---- back button: go back in the page, else leave (or hide if running in background mode)
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else if (keep) moveTaskToBack(true);
        else super.onBackPressed();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE && picker != null) {
            picker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            picker = null;
        }
        super.onActivityResult(req, res, data);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (req == REQ_NOTIF) {
            callJs(results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED);
        }
        if (req == REQ_MEDIA && mediaRequest != null) {
            PermissionRequest r = mediaRequest;
            mediaRequest = null;
            grantMedia(r);
        }
        if (req == REQ_GEO && geoCallback != null) {
            geoCallback.invoke(geoOrigin, hasLocation(), false);
            geoCallback = null;
        }
        super.onRequestPermissionsResult(req, perms, results);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingInstall != null) {
            Uri u = pendingInstall;
            pendingInstall = null;
            if (Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) launchInstall(u);
        }
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            tts.shutdown();
            tts = null;
        }
        if (!keep && web != null) web.destroy();
        super.onDestroy();
    }

    // ---- camera / microphone / location
    static String permissionFor(String resource) {
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) return Manifest.permission.CAMERA;
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) return Manifest.permission.RECORD_AUDIO;
        return null;
    }

    boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    boolean hasLocation() {
        return granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    void askMedia(PermissionRequest request) {
        if (request.getOrigin() == null || !"file".equals(request.getOrigin().getScheme())) {
            request.deny();
            return;
        }
        List<String> need = new ArrayList<>();
        for (String resource : request.getResources()) {
            String p = permissionFor(resource);
            if (p != null && !granted(p)) need.add(p);
        }
        if (need.isEmpty()) {
            grantMedia(request);
            return;
        }
        if (mediaRequest != null) mediaRequest.deny();
        mediaRequest = request;
        requestPermissions(need.toArray(new String[0]), REQ_MEDIA);
    }

    void grantMedia(PermissionRequest request) {
        List<String> ok = new ArrayList<>();
        for (String resource : request.getResources()) {
            String p = permissionFor(resource);
            if (p != null && granted(p)) ok.add(resource);
        }
        if (ok.isEmpty()) request.deny();
        else request.grant(ok.toArray(new String[0]));
    }

    // ---- share and text-to-speech (WebView has neither navigator.share nor speechSynthesis)
    static final String POLYFILL = "(function(){if(window.__apkPoly)return;window.__apkPoly=1;"
        + "if(!navigator.share)navigator.share=function(d){d=d||{};ApkShell.share([d.title,d.text,d.url].filter(Boolean).join('\\n'));return Promise.resolve()};"
        + "if(window.speechSynthesis)return;var q={},n=0;"
        + "window.SpeechSynthesisUtterance=function(t){this.text=t||'';this.lang='';this.rate=1;this.pitch=1;this.onend=null;this.onerror=null};"
        + "var S={speaking:false,pending:false,paused:false,getVoices:function(){return[]},pause:function(){},resume:function(){},"
        + "speak:function(u){var id='u'+(++n);q[id]=u;S.speaking=true;ApkShell.ttsSpeak(id,String(u.text),u.lang||'',Number(u.rate)||1,Number(u.pitch)||1)},"
        + "cancel:function(){q={};S.speaking=false;ApkShell.ttsStop()}};"
        + "window.speechSynthesis=S;"
        + "window.__apkTts=function(id,ok){var u=q[id];if(!u)return;delete q[id];S.speaking=Object.keys(q).length>0;var f=ok?u.onend:u.onerror;if(f)f.call(u,{})}})()";

    void ttsDone(final String id, final boolean ok) {
        web.post(() -> web.evaluateJavascript("window.__apkTts&&window.__apkTts(" + q(id) + "," + ok + ")", null));
    }

    void speak(String[] item) {
        ttsQueue.add(item);
        if (tts == null) {
            ttsReady = false;
            tts = new TextToSpeech(this, status -> runOnUiThread(() -> {
                if (status != TextToSpeech.SUCCESS) {
                    for (String[] u : ttsQueue) ttsDone(u[0], false);
                    ttsQueue.clear();
                    if (tts != null) tts.shutdown();
                    tts = null;
                    toast("محرك النطق غير متوفر على هذا الهاتف");
                    return;
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { }
                    @Override public void onDone(String id) { ttsDone(id, true); }
                    @Override public void onError(String id) { ttsDone(id, false); }
                });
                ttsReady = true;
                flushSpeech();
            }));
        } else if (ttsReady) {
            flushSpeech();
        }
    }

    // item = {id, text, lang, rate, pitch}
    void flushSpeech() {
        for (String[] u : ttsQueue) {
            tts.setLanguage(u[2].length() == 0 ? Locale.getDefault() : Locale.forLanguageTag(u[2]));
            tts.setSpeechRate(Float.parseFloat(u[3]));
            tts.setPitch(Float.parseFloat(u[4]));
            if (tts.speak(u[1], TextToSpeech.QUEUE_ADD, null, u[0]) == TextToSpeech.ERROR) ttsDone(u[0], false);
        }
        ttsQueue.clear();
    }

    // ---- helpers
    void callJs(final boolean ok) {
        web.post(() -> web.evaluateJavascript("window.__apkPerm&&window.__apkPerm(" + ok + ")", null));
    }

    boolean hasNotifPermission() {
        return Build.VERSION.SDK_INT < 33 || checkSelfPermission(NOTIF_PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            CharSequence label = getApplicationInfo().loadLabel(getPackageManager());
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_HIGH));
        }
    }

    void post(String title, String body) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Intent open = new Intent(this, Main.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        nb.setSmallIcon(getApplicationInfo().icon)
          .setContentTitle(title)
          .setContentText(body)
          .setAutoCancel(true)
          .setContentIntent(pi);
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(Notification.PRIORITY_HIGH);
        nm.notify(nid++, nb.build());
    }


    // ---- downloads (blob: files are streamed out of the page in chunks and saved to Downloads)
    static String q(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "").replace("\r", "") + "'";
    }

    void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(Main.this, msg, Toast.LENGTH_LONG).show());
    }

    void handleDownload(String url, String ua, String cd, String mime) {
        if (mime == null || mime.length() == 0) mime = "application/octet-stream";
        String name = URLUtil.guessFileName(url, cd, mime);
        if (url.startsWith("blob:")) {
            final String js = "(function(){var N=(window.__apkDl&&window.__apkDl[" + q(url) + "])||" + q(name) + ",M=" + q(mime) + ";"
                + "var x=new XMLHttpRequest();x.open('GET'," + q(url) + ");x.responseType='blob';"
                + "x.onload=function(){var b=x.response,C=524288,o=0;"
                + "try{ApkShell.saveBegin(N,M);"
                + "(function next(){if(o>=b.size){ApkShell.saveEnd(true);return}"
                + "var r=new FileReader();"
                + "r.onload=function(){ApkShell.saveChunk(String(r.result).split(',')[1]);o+=C;next()};"
                + "r.onerror=function(){ApkShell.saveEnd(false)};"
                + "r.readAsDataURL(b.slice(o,o+C))})()"
                + "}catch(e){try{ApkShell.saveEnd(false)}catch(_){}}};"
                + "x.onerror=function(){try{ApkShell.saveEnd(false)}catch(_){}};x.send()})()";
            web.post(() -> web.evaluateJavascript(js, null));
        } else if (url.startsWith("http:") || url.startsWith("https:")) {
            try {
                DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
                r.setMimeType(mime);
                if (ua != null) r.addRequestHeader("User-Agent", ua);
                r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
                toast("بدأ التنزيل: " + name);
            } catch (Exception e) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
            }
        }
    }

    synchronized void saveBegin(String name, String mime) {
        saveAbort();
        try {
            if (name == null || name.length() == 0) name = "download";
            name = name.replace("/", "_").replace("\\", "_");
            saveName = name;
            saveMime = mime;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                saveUri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                saveOut = getContentResolver().openOutputStream(saveUri);
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                dir.mkdirs();
                saveFile = new File(dir, name);
                saveOut = new FileOutputStream(saveFile);
            }
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    synchronized void saveChunk(String b64) {
        if (saveOut == null) return;
        try {
            saveOut.write(Base64.decode(b64, Base64.DEFAULT));
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    synchronized void saveEnd(boolean ok) {
        if (saveOut == null) return;
        try {
            saveOut.close();
            saveOut = null;
            if (ok) {
                final Uri done = saveUri;
                final String nm = saveName;
                toast("تم الحفظ في التنزيلات: " + nm);
                saveUri = null;
                saveFile = null;
                if (done != null && nm != null && nm.toLowerCase().endsWith(".apk")) {
                    runOnUiThread(() -> offerInstall(done));
                }
            } else {
                saveAbort();
                toast("تعذّر حفظ الملف");
            }
        } catch (Exception e) {
            saveAbort();
            toast("تعذّر حفظ الملف");
        }
    }

    // ---- open the system installer right after an .apk was saved (needs REQUEST_INSTALL_PACKAGES in the manifest)
    boolean declaresInstall() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
            if (pi.requestedPermissions != null) {
                for (String p : pi.requestedPermissions) {
                    if ("android.permission.REQUEST_INSTALL_PACKAGES".equals(p)) return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    void launchInstall(Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("افتح الملف من مجلد التنزيلات لتثبيته");
        }
    }

    void offerInstall(Uri uri) {
        if (Build.VERSION.SDK_INT < 26 || !declaresInstall()) return;
        if (getPackageManager().canRequestPackageInstalls()) {
            launchInstall(uri);
        } else {
            pendingInstall = uri;
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                toast("اسمح لهذا التطبيق بتثبيت التطبيقات ثم ارجع إليه");
            } catch (Exception e) {
                pendingInstall = null;
            }
        }
    }

    synchronized void saveAbort() {
        try { if (saveOut != null) saveOut.close(); } catch (Exception ignored) { }
        saveOut = null;
        try { if (saveUri != null) getContentResolver().delete(saveUri, null, null); } catch (Exception ignored) { }
        try { if (saveFile != null) saveFile.delete(); } catch (Exception ignored) { }
        saveUri = null;
        saveFile = null;
    }

    // ---- bridge exposed to the page as window.ApkShell
    class Bridge {
        @JavascriptInterface
        public boolean hasPermission() { return hasNotifPermission(); }

        @JavascriptInterface
        public void requestPermission() {
            runOnUiThread(() -> {
                if (hasNotifPermission()) callJs(true);
                else requestPermissions(new String[]{NOTIF_PERMISSION}, REQ_NOTIF);
            });
        }

        @JavascriptInterface
        public void notify(final String title, final String body) {
            runOnUiThread(() -> post(title, body));
        }

        @JavascriptInterface
        public void keepAlive(final boolean on) {
            runOnUiThread(() -> {
                keep = on;
                if (on) KeepAlive.reset();
                Intent i = new Intent(Main.this, KeepAlive.class);
                if (on) {
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                    else startService(i);
                } else {
                    stopService(i);
                }
            });
        }

        @JavascriptInterface
        public void saveBegin(String name, String mime) { Main.this.saveBegin(name, mime); }

        @JavascriptInterface
        public void saveChunk(String b64) { Main.this.saveChunk(b64); }

        @JavascriptInterface
        public void saveEnd(boolean ok) { Main.this.saveEnd(ok); }

        // title/text of the background notification; endMs > 0 shows a live countdown until that time (epoch ms)
        @JavascriptInterface
        public void setNotice(final String title, final String text, final long endMs) {
            runOnUiThread(() -> KeepAlive.update(Main.this, title, text, endMs));
        }

        @JavascriptInterface
        public boolean isKeepAlive() { return keep; }

        @JavascriptInterface
        public void share(final String text) {
            runOnUiThread(() -> {
                try {
                    Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
                    startActivity(Intent.createChooser(i, null));
                } catch (Exception e) {
                    Main.this.toast("تعذّرت المشاركة");
                }
            });
        }

        @JavascriptInterface
        public void ttsSpeak(String id, String text, String lang, float rate, float pitch) {
            final String[] item = {id, text, lang, String.valueOf(rate), String.valueOf(pitch)};
            runOnUiThread(() -> speak(item));
        }

        @JavascriptInterface
        public void ttsStop() {
            runOnUiThread(() -> {
                ttsQueue.clear();
                if (tts != null) tts.stop();
            });
        }

        @JavascriptInterface
        public void minimize() { runOnUiThread(() -> moveTaskToBack(true)); }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(() -> {
                keep = false;
                stopService(new Intent(Main.this, KeepAlive.class));
                if (Build.VERSION.SDK_INT >= 21) finishAndRemoveTask();
                else finish();
            });
        }
    }
}
