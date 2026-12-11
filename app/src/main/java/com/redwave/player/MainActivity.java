package com.redwave.player;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMS = 101;
    private static final long WAKELOCK_MAX_MS = 6L * 60 * 60 * 1000; // renovado a cada atualizacao

    private WebView webView;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private MediaSessionCompat mediaSession;
    private PowerManager.WakeLock wakeLock;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean receiversRegistered = false;
    private Bitmap coverBitmap;   // capa da musica atual (ou null)
    private Bitmap defaultArt;    // capa padrao RedWave
    private String lastTitle = "RedWave";
    private String lastArtist = "RedWave";
    private long lastDurationMs = 0;
    private long lastToggleMs = 0;
    private ShareServer shareServer;

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    /**
     * Pausa so quando o AUDIO some: fone P2/USB desplugado, ou um dispositivo
     * Bluetooth de AUDIO desconectado (relogio, teclado etc. nao pausam mais).
     */
    private final BroadcastReceiver headsetReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) return;
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
                triggerWebPause();
            } else if (Intent.ACTION_HEADSET_PLUG.equals(action)) {
                if (intent.getIntExtra("state", -1) == 0) triggerWebPause();
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                if (isBluetoothAudioDevice(intent)) triggerWebPause();
            }
        }
    };

    private final AudioDeviceCallback audioDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            for (AudioDeviceInfo dev : removedDevices) {
                int type = dev.getType();
                if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET
                        || type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    triggerWebPause();
                    break;
                }
            }
        }
    };

    /** Ponte JS -> Android: o player informa o estado REAL (tocando/pausado, faixa, posicao). */
    public class Bridge {
        @JavascriptInterface
        public void setPlaybackInfo(boolean isPlaying, String title, String artist,
                                    long positionMs, long durationMs, float speed) {
            runOnUiThread(() -> updatePlaybackState(isPlaying, title, artist, positionMs, durationMs, speed));
        }

        // ---- Compartilhar musicas com o PC pelo Wi-Fi ----
        @JavascriptInterface
        public void shareStart() {
            shareServer.reset();
        }

        @JavascriptInterface
        public void shareBegin(String fileName) {
            try {
                shareServer.begin(fileName);
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void shareChunk(String b64) {
            try {
                shareServer.chunk(b64);
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void shareEnd() {
            shareServer.end();
        }

        @JavascriptInterface
        public String shareServe() {
            return shareServer.serve();
        }

        @JavascriptInterface
        public void shareStop() {
            shareServer.stop();
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("RedWave", text));
            });
        }

        /** Capa da musica (data:image/...;base64,...) ou vazio para usar a capa padrao do RedWave. */
        @JavascriptInterface
        public void setCover(String dataUrl) {
            Bitmap bm = null;
            try {
                if (dataUrl != null) {
                    int comma = dataUrl.indexOf(',');
                    if (dataUrl.startsWith("data:image") && comma > 0) {
                        byte[] bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                        int sample = 1;
                        while (o.outWidth / sample > 600 || o.outHeight / sample > 600) sample *= 2;
                        o = new BitmapFactory.Options();
                        o.inSampleSize = sample;
                        bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                    }
                }
            } catch (Throwable ignored) {
                bm = null;
            }
            final Bitmap result = bm;
            runOnUiThread(() -> {
                coverBitmap = result;
                applyMetadata();
            });
        }
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.parseColor("#08080A"));
        getWindow().setNavigationBarColor(Color.parseColor("#0C0C0F"));

        webView = new WebView(this) {
            @Override
            protected void onWindowVisibilityChanged(int visibility) {
                // Impede o WebView de pausar o JavaScript/Audio quando a tela apaga
                if (visibility != View.GONE) {
                    super.onWindowVisibilityChanged(View.VISIBLE);
                }
            }
        };
        setContentView(webView);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setBackgroundColor(Color.parseColor("#08080A"));
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.setWebViewClient(new WebViewClient() {
            // Serve o processador de audio (AudioWorklet) por um endereco https "virtual",
            // porque o WebView bloqueia carregar worklet direto de file://.
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("https".equals(u.getScheme()) && "redwave.local".equals(u.getHost())
                        && "/hpss-worklet.js".equals(u.getPath())) {
                    try {
                        InputStream is = getAssets().open("hpss-worklet.js");
                        Map<String, String> headers = new HashMap<>();
                        headers.put("Access-Control-Allow-Origin", "*");
                        return new WebResourceResponse("application/javascript", "UTF-8", 200, "OK", headers, is);
                    } catch (IOException e) {
                        return null;
                    }
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/mp4", "image/*"});
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                fileChooserLauncher.launch(Intent.createChooser(intent, "Selecionar arquivos"));
                return true;
            }
        });

        shareServer = new ShareServer(this);
        setupAudioAndMediaSession();
        registerHardwareReceivers();
        startBackgroundAudioService();
        requestRuntimePermissions();

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void setupAudioAndMediaSession() {
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setOnAudioFocusChangeListener(focusChange -> {
                        if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            triggerWebPause();
                        }
                    })
                    .build();
            audioManager.requestAudioFocus(focusRequest);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, null);
        }

        mediaSession = new MediaSessionCompat(this, "RedWaveSession");
        mediaSession.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);

        // Estado inicial: pausado (o JS atualiza assim que a musica toca)
        mediaSession.setPlaybackState(buildState(false, 0, 1f));

        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                sendMediaCommand("play");
            }

            @Override
            public void onPause() {
                sendMediaCommand("pause");
            }

            @Override
            public void onSkipToNext() {
                sendMediaCommand("next");
            }

            @Override
            public void onSkipToPrevious() {
                sendMediaCommand("prev");
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonEvent) {
                KeyEvent ke = mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = ke.getKeyCode();
                    if (ke.getRepeatCount() > 0) return true;
                    if (code == KeyEvent.KEYCODE_HEADSETHOOK || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastToggleMs < 350) return true; // fone que manda o botao duas vezes
                        lastToggleMs = now;
                        sendMediaCommand("toggle");
                        return true;
                    } else if (code == KeyEvent.KEYCODE_MEDIA_PLAY) {
                        sendMediaCommand("play");
                        return true;
                    } else if (code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                        sendMediaCommand("pause");
                        return true;
                    } else if (code == KeyEvent.KEYCODE_MEDIA_NEXT) {
                        sendMediaCommand("next");
                        return true;
                    } else if (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                        sendMediaCommand("prev");
                        return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonEvent);
            }
        });
        Intent mbi = new Intent(Intent.ACTION_MEDIA_BUTTON);
        mbi.setComponent(new ComponentName(this, MediaButtonBroadcastReceiver.class));
        mediaSession.setMediaButtonReceiver(PendingIntent.getBroadcast(this, 0, mbi,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0));
        mediaSession.setActive(true);
        AudioKeepAliveService.sessionToken = mediaSession.getSessionToken();
        AudioKeepAliveService.session = mediaSession;

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RedWave::AudioWakeLock");
        wakeLock.setReferenceCounted(false);
        // O wake lock so e segurado enquanto a musica TOCA (ver updatePlaybackState).
    }

    private PlaybackStateCompat buildState(boolean playing, long positionMs, float speed) {
        return new PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY
                        | PlaybackStateCompat.ACTION_PAUSE
                        | PlaybackStateCompat.ACTION_PLAY_PAUSE
                        | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                        | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                        Math.max(0, positionMs), playing ? speed : 0f)
                .build();
    }

    private void updatePlaybackState(boolean playing, String title, String artist,
                                     long positionMs, long durationMs, float speed) {
        if (mediaSession == null) return;
        mediaSession.setPlaybackState(buildState(playing, positionMs, speed <= 0 ? 1f : speed));
        lastTitle = title;
        lastArtist = artist;
        lastDurationMs = durationMs;
        applyMetadata();

        if (wakeLock != null) {
            if (playing) {
                wakeLock.acquire(WAKELOCK_MAX_MS);
            } else if (wakeLock.isHeld()) {
                wakeLock.release();
            }
        }
        AudioKeepAliveService.update(this, title, artist, playing);
    }

    private Bitmap currentArt() {
        if (coverBitmap != null) return coverBitmap;
        if (defaultArt == null) defaultArt = buildDefaultArt();
        return defaultArt;
    }

    /** Capa padrao: degrade vermelho do RedWave com as ondas brancas. */
    private Bitmap buildDefaultArt() {
        int s = 512;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, s, s, Color.parseColor("#D90416"),
                Color.parseColor("#2C0408"), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, s, s, p);
        p.setShader(null);
        p.setColor(Color.WHITE);
        p.setAlpha(235);
        float[] h = {0.22f, 0.42f, 0.66f, 0.42f, 0.22f};
        float bw = s * 0.07f, gap = s * 0.065f;
        float x = (s - (5 * bw + 4 * gap)) / 2f;
        for (float hh : h) {
            float bh = s * hh;
            c.drawRoundRect(new RectF(x, (s - bh) / 2f, x + bw, (s + bh) / 2f), bw / 2f, bw / 2f, p);
            x += bw + gap;
        }
        return bm;
    }

    private void applyMetadata() {
        if (mediaSession == null) return;
        Bitmap art = currentArt();
        mediaSession.setMetadata(new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, lastTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, lastArtist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "RedWave")
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ART, art)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, lastDurationMs > 0 ? lastDurationMs : -1)
                .build());
        AudioKeepAliveService.art = art;
    }

    private boolean isBluetoothAudioDevice(Intent intent) {
        try {
            BluetoothDevice d;
            if (Build.VERSION.SDK_INT >= 33) {
                d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            } else {
                d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            }
            if (d == null) return false;
            BluetoothClass c = d.getBluetoothClass();
            return c != null && c.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO;
        } catch (SecurityException e) {
            // Sem permissao BLUETOOTH_CONNECT: AudioDeviceCallback e BECOMING_NOISY cobrem o caso.
            return false;
        }
    }

    private void registerHardwareReceivers() {
        if (receiversRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        filter.addAction(Intent.ACTION_HEADSET_PLUG);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        registerReceiver(headsetReceiver, filter);
        receiversRegistered = true;
    }

    private void startBackgroundAudioService() {
        Intent serviceIntent = new Intent(this, AudioKeepAliveService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }
    }

    private void requestRuntimePermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addIfMissing(need, Manifest.permission.POST_NOTIFICATIONS);
            addIfMissing(need, Manifest.permission.READ_MEDIA_AUDIO);
            addIfMissing(need, Manifest.permission.READ_MEDIA_VIDEO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            addIfMissing(need, Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void addIfMissing(List<String> list, String perm) {
        if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
            list.add(perm);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            // Reposta a notificacao do servico agora que a permissao pode ter sido concedida.
            startBackgroundAudioService();
        }
    }

    private void triggerWebPause() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("if(window.onNativeHeadsetDisconnected)window.onNativeHeadsetDisconnected();", null);
            }
        });
    }

    private void sendMediaCommand(String cmd) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.onResume();
                webView.resumeTimers();
                webView.evaluateJavascript("if(window.onNativeMediaCommand)window.onNativeMediaCommand('" + cmd + "');", null);
            }
        });
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        if (receiversRegistered) {
            unregisterReceiver(headsetReceiver);
            receiversRegistered = false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioManager != null) {
            audioManager.unregisterAudioDeviceCallback(audioDeviceCallback);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
        if (shareServer != null) shareServer.stop();
        if (webView != null) {
            try {
                webView.evaluateJavascript("try{document.querySelectorAll('audio,video').forEach(function(m){m.pause()})}catch(e){}", null);
                webView.loadUrl("about:blank");
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.removeAllViews();
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
        if (mediaSession != null) {
            AudioKeepAliveService.sessionToken = null;
            AudioKeepAliveService.session = null;
            mediaSession.release();
            AudioKeepAliveService.art = null;
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        stopService(new Intent(this, AudioKeepAliveService.class));
        super.onDestroy();
    }
}
