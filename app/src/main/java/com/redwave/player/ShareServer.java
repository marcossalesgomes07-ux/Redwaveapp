package com.redwave.player;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Base64;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Compartilha musicas do celular com o PC pela rede Wi-Fi: o app abre um mini servidor
 * e o PC baixa pelo navegador. O endereco leva um codigo aleatorio (so quem tem o link acessa).
 */
public class ShareServer {
    private static class Item {
        String name;
        File file;
        long size;
    }

    private final Context ctx;
    private final File dir;
    private final List<Item> items = new ArrayList<>();
    private volatile List<Item> served = new ArrayList<>();
    private OutputStream cur;
    private Item curItem;
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running = false;
    private String token = "";
    private WifiManager.WifiLock wifiLock;

    public ShareServer(Context c) {
        ctx = c.getApplicationContext();
        dir = new File(ctx.getCacheDir(), "share");
        clearDir();
    }

    // ---------------- recebimento dos arquivos vindos do player ----------------

    public synchronized void reset() {
        stop();
        clearDir();
        dir.mkdirs();
    }

    public synchronized void begin(String name) throws IOException {
        closeCur();
        dir.mkdirs();
        Item it = new Item();
        it.name = uniqueName(sanitize(name));
        it.file = new File(dir, items.size() + ".bin");
        cur = new BufferedOutputStream(new FileOutputStream(it.file));
        curItem = it;
    }

    public synchronized void chunk(String b64) throws IOException {
        if (cur == null || b64 == null) return;
        byte[] b = Base64.decode(b64, Base64.DEFAULT);
        cur.write(b);
        curItem.size += b.length;
    }

    public synchronized void end() {
        closeCur();
    }

    private void closeCur() {
        try {
            if (cur != null) cur.close();
        } catch (IOException ignored) {
        }
        if (curItem != null) items.add(curItem);
        cur = null;
        curItem = null;
    }

    // ---------------- servidor ----------------

    public synchronized String serve() {
        closeCur();
        if (items.isEmpty()) return "{\"ok\":false,\"err\":\"empty\"}";
        String ip = localIp();
        if (ip == null) return "{\"ok\":false,\"err\":\"nowifi\"}";
        try {
            if (running) stopServerOnly();
            server = null;
            for (int port = 8080; port < 8100 && server == null; port++) {
                try {
                    server = new ServerSocket(port);
                } catch (IOException ignored) {
                }
            }
            if (server == null) return "{\"ok\":false,\"err\":\"port\"}";
            token = randomToken();
            served = new ArrayList<>(items);
            running = true;
            pool = Executors.newFixedThreadPool(4);
            try {
                WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "RedWave::Share");
                    wifiLock.acquire();
                }
            } catch (Throwable ignored) {
            }
            final ServerSocket ss = server;
            final ExecutorService ex = pool;
            Thread t = new Thread(() -> {
                while (running) {
                    try {
                        final Socket s = ss.accept();
                        ex.execute(() -> handle(s));
                    } catch (Throwable e) {
                        if (!running) break;
                    }
                }
            }, "RedWaveShare");
            t.setDaemon(true);
            t.start();
            return "{\"ok\":true,\"url\":\"http://" + ip + ":" + server.getLocalPort() + "/" + token
                    + "/\",\"count\":" + served.size() + "}";
        } catch (Throwable e) {
            return "{\"ok\":false,\"err\":\"port\"}";
        }
    }

    public synchronized void stop() {
        stopServerOnly();
        closeCur();
        items.clear();
        served = new ArrayList<>();
        clearDir();
    }

    private void stopServerOnly() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        if (pool != null) pool.shutdownNow();
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
        wifiLock = null;
        server = null;
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(20000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.ISO_8859_1));
            String line = in.readLine();
            if (line == null) return;
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) {
                // cabecalhos ignorados
            }
            OutputStream out = new BufferedOutputStream(sock.getOutputStream());
            String[] p = line.split(" ");
            if (p.length < 2 || !"GET".equals(p[0])) {
                text(out, 405, "Metodo nao permitido");
                return;
            }
            String path = p[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String pre = "/" + token;
            if (!path.startsWith(pre)) {
                text(out, 404, "Nao encontrado");
                return;
            }
            String rest = path.substring(pre.length());
            if (rest.isEmpty()) {
                out.write(("HTTP/1.1 301 Moved Permanently\r\nLocation: " + pre + "/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            } else if (rest.equals("/")) {
                page(out);
            } else if (rest.startsWith("/f/")) {
                file(out, rest.substring(3));
            } else if (rest.equals("/all.zip")) {
                zip(out);
            } else {
                text(out, 404, "Nao encontrado");
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void text(OutputStream out, int code, String msg) throws IOException {
        byte[] b = msg.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + code + " X\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(b);
        out.flush();
    }

    private void page(OutputStream out) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("<!doctype html><html lang=\"pt-BR\"><head><meta charset=\"utf-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>RedWave</title><style>")
                .append("body{margin:0;background:#08080A;color:#F5F5F7;font-family:Segoe UI,Roboto,sans-serif}")
                .append("main{max-width:760px;margin:0 auto;padding:28px 18px 60px}")
                .append("h1{font-size:28px;margin:0 0 4px}h1 span{color:#E50914}p{color:#9A9AA4;margin:0 0 22px}")
                .append(".all{display:inline-block;background:#E50914;color:#fff;text-decoration:none;font-weight:700;padding:12px 20px;border-radius:999px;margin-bottom:22px}")
                .append("ul{list-style:none;margin:0;padding:0}li{display:flex;align-items:center;gap:12px;background:#18181C;border:1px solid rgba(255,255,255,.08);border-radius:14px;padding:12px 14px;margin-bottom:10px}")
                .append("li a.n{flex:1;color:#F5F5F7;text-decoration:none;font-weight:600;word-break:break-word}li small{color:#9A9AA4;white-space:nowrap}")
                .append("li a.d{background:#212127;color:#fff;text-decoration:none;padding:8px 14px;border-radius:999px;font-size:14px}")
                .append("</style></head><body><main><h1>Red<span>Wave</span></h1><p>")
                .append(served.size()).append(served.size() == 1 ? " música" : " músicas")
                .append(" compartilhadas pelo celular. Toque para baixar.</p>");
        if (served.size() > 1) sb.append("<a class=\"all\" href=\"all.zip\">Baixar todas (.zip)</a>");
        sb.append("<ul>");
        for (int i = 0; i < served.size(); i++) {
            Item it = served.get(i);
            sb.append("<li><a class=\"n\" href=\"f/").append(i).append("\">").append(esc(it.name)).append("</a><small>")
                    .append(fmtSize(it.size)).append("</small><a class=\"d\" href=\"f/").append(i).append("\">Baixar</a></li>");
        }
        sb.append("</ul></main></body></html>");
        byte[] b = sb.toString().getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(b);
        out.flush();
    }

    private void file(OutputStream out, String idx) throws IOException {
        int i;
        try {
            i = Integer.parseInt(idx);
        } catch (NumberFormatException e) {
            text(out, 404, "Nao encontrado");
            return;
        }
        List<Item> s = served;
        if (i < 0 || i >= s.size()) {
            text(out, 404, "Nao encontrado");
            return;
        }
        Item it = s.get(i);
        String ascii = it.name.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "'");
        String enc = URLEncoder.encode(it.name, "UTF-8").replace("+", "%20");
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: " + it.file.length()
                + "\r\nContent-Disposition: attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + enc
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        copy(it.file, out);
        out.flush();
    }

    private void zip(OutputStream out) throws IOException {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\n"
                + "Content-Disposition: attachment; filename=\"RedWave-musicas.zip\"\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        ZipOutputStream z = new ZipOutputStream(out);
        z.setLevel(Deflater.NO_COMPRESSION);
        for (Item it : served) {
            z.putNextEntry(new ZipEntry(it.name));
            copy(it.file, z);
            z.closeEntry();
        }
        z.finish();
        out.flush();
    }

    private void copy(File f, OutputStream out) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    // ---------------- utilidades ----------------

    private String localIp() {
        String fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName().toLowerCase(Locale.ROOT);
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("v4-") || n.startsWith("tun")
                        || n.startsWith("dummy") || n.startsWith("p2p")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (n.startsWith("wlan") || n.startsWith("swlan") || n.startsWith("ap") || n.startsWith("eth")) {
                            return a.getHostAddress();
                        }
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private String randomToken() {
        String abc = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(abc.charAt(r.nextInt(abc.length())));
        return sb.toString();
    }

    private String sanitize(String name) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return s.isEmpty() ? "musica.mp3" : s;
    }

    private String uniqueName(String name) {
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        String cand = name;
        int n = 2;
        while (exists(cand)) cand = base + " (" + (n++) + ")" + ext;
        return cand;
    }

    private boolean exists(String name) {
        for (Item it : items) if (it.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private String fmtSize(long b) {
        if (b >= 1048576) return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        return Math.max(1, b / 1024) + " KB";
    }

    private void clearDir() {
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) f.delete();
    }
}
