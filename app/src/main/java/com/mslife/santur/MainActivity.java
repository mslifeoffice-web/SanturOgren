package com.mslife.santur;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.URL;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class MainActivity extends Activity {

    private WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    // Proxy / VPN ayarları (yalnızca bu uygulamanın istekleri için)
    private volatile boolean proxyOn = false;
    private volatile String proxyType = "http";
    private volatile String proxyHost = "";
    private volatile int proxyPort = 0;
    private volatile String proxyUser = "";
    private volatile String proxyPass = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#0F1117"));
        getWindow().setNavigationBarColor(Color.parseColor("#0F1117"));

        // HTTPS'i proxy üzerinden tünellerken temel kimlik doğrulamaya izin ver
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        System.setProperty("jdk.http.auth.proxying.disabledSchemes", "");
        Authenticator.setDefault(new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                if (proxyOn && proxyUser.length() > 0 && getRequestorType() == RequestorType.PROXY) {
                    return new PasswordAuthentication(proxyUser, proxyPass.toCharArray());
                }
                return null;
            }
        });

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0F1117"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
                try {
                    startActivityForResult(Intent.createChooser(i, "Video veya ses seç"), PICK_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    toast("Dosya seçici açılamadı");
                    return false;
                }
                return true;
            }
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    private static final int PICK_FILE = 4711;
    private ValueCallback<Uri[]> fileCallback;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILE || fileCallback == null) return;
        Uri[] res = null;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) res = new Uri[]{data.getData()};
        fileCallback.onReceiveValue(res);
        fileCallback = null;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.onBack && window.onBack()) ? 'yes' : 'no'", value -> {
            if (value == null || !value.contains("yes")) {
                MainActivity.super.onBackPressed();
            }
        });
    }

    @Override
    protected void onDestroy() {
        pool.shutdownNow();
        super.onDestroy();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("santur", Context.MODE_PRIVATE);
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        is.close();
        return bos.toByteArray();
    }

    private OkHttpClient baseClient;
    private OkHttpClient cachedClient;
    private String cachedKey = "";

    /** Proxy ayarlarına göre OkHttp istemcisi (HTTPS tüneli için proxy kimlik doğrulaması dahil). */
    private synchronized OkHttpClient client() {
        if (baseClient == null) {
            baseClient = new OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(300, TimeUnit.SECONDS)
                    .writeTimeout(120, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build();
        }
        boolean use = proxyOn && proxyHost.length() > 0 && proxyPort > 0;
        if (!use) return baseClient;
        String key = proxyType + "|" + proxyHost + "|" + proxyPort + "|" + proxyUser + "|" + proxyPass;
        if (cachedClient != null && key.equals(cachedKey)) return cachedClient;
        final boolean socks = "socks".equals(proxyType);
        Proxy p = new Proxy(socks ? Proxy.Type.SOCKS : Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(proxyHost, proxyPort));
        final String user = proxyUser, pass = proxyPass;
        OkHttpClient.Builder b = baseClient.newBuilder().proxy(p);
        if (!socks && user.length() > 0) {
            b.proxyAuthenticator((route, response) -> {
                if (response.request().header("Proxy-Authorization") != null) return null;
                return response.request().newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(user, pass))
                        .build();
            });
        }
        cachedClient = b.build();
        cachedKey = key;
        return cachedClient;
    }

    private Request.Builder reqBuilder(String url, String headersJson) throws Exception {
        Request.Builder rb = new Request.Builder().url(url);
        if (headersJson != null && headersJson.length() > 0) {
            JSONObject h = new JSONObject(headersJson);
            Iterator<String> it = h.keys();
            while (it.hasNext()) {
                String k = it.next();
                rb.header(k, h.getString(k));
            }
        }
        return rb;
    }

    private void done(String id, int status, String ctype, String data) {
        final String js = "window.__nativeDone(" + JSONObject.quote(id) + "," + status + ","
                + JSONObject.quote(ctype) + "," + JSONObject.quote(data) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private Uri insertMedia(String kind, String name, String mime) {
        ContentValues v = new ContentValues();
        Uri coll;
        String dir;
        if ("audio".equals(kind)) {
            coll = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
            dir = Environment.DIRECTORY_MUSIC;
        } else if ("video".equals(kind)) {
            coll = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            dir = Environment.DIRECTORY_MOVIES;
        } else {
            coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            dir = Environment.DIRECTORY_PICTURES;
        }
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir + "/Uygulama");
        return getContentResolver().insert(coll, v);
    }

    private OutputStream mediaStream(String kind, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            Uri uri = insertMedia(kind, name, mime);
            if (uri == null) throw new Exception("Galeri erişimi yok");
            return getContentResolver().openOutputStream(uri);
        }
        String d = "audio".equals(kind) ? Environment.DIRECTORY_MUSIC
                : ("video".equals(kind) ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES);
        File dir = getExternalFilesDir(d);
        return new FileOutputStream(new File(dir, name));
    }

    private static String extFor(String mime) {
        if (mime == null) return ".bin";
        if (mime.contains("jpeg")) return ".jpg";
        if (mime.contains("png")) return ".png";
        if (mime.contains("webp")) return ".webp";
        if (mime.contains("mpeg") || mime.contains("mp3")) return ".mp3";
        if (mime.contains("wav")) return ".wav";
        if (mime.contains("ogg")) return ".ogg";
        if (mime.contains("flac")) return ".flac";
        if (mime.contains("mp4")) return ".mp4";
        if (mime.contains("webm")) return ".webm";
        return ".bin";
    }

    /** JavaScript'in çağırdığı yerel köprü. Ağ istekleri burada yapılır (CORS sorunu olmaz). */
    public class Bridge {

        @JavascriptInterface
        public String load() {
            return prefs().getString("data", "");
        }

        @JavascriptInterface
        public void save(String data) {
            prefs().edit().putString("data", data).apply();
        }

        @JavascriptInterface
        public void toastMsg(String msg) {
            toast(msg);
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Uygulama", text));
                    Toast.makeText(MainActivity.this, "Panoya kopyalandı", Toast.LENGTH_SHORT).show();
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception e) {
                toast("Bağlantı açılamadı");
            }
        }

        @JavascriptInterface
        public void setProxy(boolean on, String type, String host, int port, String user, String pass) {
            proxyType = type == null ? "http" : type;
            proxyHost = host == null ? "" : host.trim();
            proxyPort = port;
            proxyUser = user == null ? "" : user;
            proxyPass = pass == null ? "" : pass;
            proxyOn = on;
        }

        /** base64 veriyi galeriye kaydeder. kind: image | audio | video */
        @JavascriptInterface
        public void saveMedia(String b64, String mime, String kind) {
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                String type = (mime != null && mime.length() > 0) ? mime : "application/octet-stream";
                String name = "YZ_" + System.currentTimeMillis() + extFor(type);
                OutputStream os = mediaStream(kind, name, type);
                if (os == null) throw new Exception("Dosya açılamadı");
                os.write(bytes);
                os.close();
                toast("audio".equals(kind) ? "Ses Müzik klasörüne kaydedildi"
                        : ("video".equals(kind) ? "Video galeriye kaydedildi" : "Görsel galeriye kaydedildi"));
            } catch (Exception e) {
                toast("Kaydedilemedi: " + e.getMessage());
            }
        }

        /** Eski sürümle uyum için */
        @JavascriptInterface
        public void saveImage(String b64, String mime) {
            saveMedia(b64, mime, "image");
        }

        /** Uygulamanın önbelleğindeki bir dosyayı galeriye kopyalar. */
        @JavascriptInterface
        public void saveFile(String path, String mime, String kind) {
            try {
                String p = path.startsWith("file://") ? path.substring(7) : path;
                String name = "YZ_" + System.currentTimeMillis() + extFor(mime);
                OutputStream os = mediaStream(kind, name, mime);
                if (os == null) throw new Exception("Dosya açılamadı");
                InputStream is = new FileInputStream(new File(p));
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
                is.close();
                os.close();
                toast("video".equals(kind) ? "Video galeriye kaydedildi" : "Kaydedildi");
            } catch (Exception e) {
                toast("Kaydedilemedi: " + e.getMessage());
            }
        }

        @JavascriptInterface
        public void deleteFile(String path) {
            try {
                String p = path.startsWith("file://") ? path.substring(7) : path;
                File f = new File(p);
                if (f.getAbsolutePath().startsWith(getCacheDir().getAbsolutePath())) f.delete();
            } catch (Exception ignored) {
            }
        }

        /** Bir adresi önbelleğe indirir; sonucu file:// yolu olarak döndürür. */
        @JavascriptInterface
        public void download(final String id, final String url, final String headersJson, final String ext) {
            pool.execute(() -> {
                int status;
                String ctype = "";
                String data;
                try {
                    Request req = reqBuilder(url, headersJson).get().build();
                    try (Response r = client().newCall(req).execute()) {
                        status = r.code();
                        String ct = r.header("Content-Type");
                        if (ct != null) ctype = ct;
                        ResponseBody rbody = r.body();
                        if (status >= 400) {
                            data = rbody == null ? "" : rbody.string();
                        } else {
                            File out = new File(getCacheDir(), "yz_" + System.currentTimeMillis() + (ext == null ? ".bin" : ext));
                            InputStream is = rbody.byteStream();
                            OutputStream os = new FileOutputStream(out);
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
                            is.close();
                            os.close();
                            data = "file://" + out.getAbsolutePath();
                        }
                    }
                } catch (Exception e) {
                    status = -1;
                    data = e.toString();
                }
                done(id, status, ctype, data);
            });
        }

        /**
         * HTTP isteği yapar, sonucu window.__nativeDone(id, durum, içerikTürü, veri) ile döndürür.
         * binary=true ise ve yanıt metin değilse veri base64 olarak döner.
         */
        @JavascriptInterface
        public void request(final String id, final String method, final String url,
                            final String headersJson, final String body, final boolean binary) {
            pool.execute(() -> {
                int status;
                String ctype = "";
                String data;
                try {
                    Request.Builder rb = reqBuilder(url, headersJson);
                    RequestBody rbody = null;
                    if (!"GET".equals(method) && !"HEAD".equals(method)) {
                        String ctHeader = null;
                        if (headersJson != null && headersJson.length() > 0) {
                            JSONObject h = new JSONObject(headersJson);
                            if (h.has("Content-Type")) ctHeader = h.getString("Content-Type");
                        }
                        MediaType mt = ctHeader == null ? null : MediaType.parse(ctHeader);
                        byte[] bytes = (body == null ? "" : body).getBytes("UTF-8");
                        rbody = RequestBody.create(bytes, mt);
                    }
                    rb.method(method, rbody);
                    try (Response r = client().newCall(rb.build()).execute()) {
                        status = r.code();
                        String ct = r.header("Content-Type");
                        if (ct != null) ctype = ct;
                        ResponseBody rsb = r.body();
                        byte[] bytes = rsb == null ? new byte[0] : rsb.bytes();
                        boolean isText = ctype.contains("json") || ctype.startsWith("text");
                        if (binary && status < 400 && !isText) {
                            data = Base64.encodeToString(bytes, Base64.NO_WRAP);
                        } else {
                            data = new String(bytes, "UTF-8");
                        }
                    }
                } catch (Exception e) {
                    status = -1;
                    data = e.toString();
                }
                done(id, status, ctype, data);
            });
        }
    }
}
