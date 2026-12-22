package com.christian.nexo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.os.BatteryManager;
import android.content.IntentFilter;
import android.widget.Toast;

import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;

/** Transmissor do Nexo: captura a tela, H.264 por hardware de baixa
 *  latencia, manda pelo cabo (rede do vinculo USB) sem buffer. */
public class SenderService extends Service {
    static final String ACTION_START = "com.christian.nexo.START";
    static final String ACTION_STOP = "com.christian.nexo.STOP";
    static volatile boolean running = false;
    static volatile String statsLine = "";

    private MediaProjection projection;
    private VirtualDisplay vdisplay;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private Thread worker;
    private volatile boolean stop = false;
    private View blackOverlay;
    private View stopOverlay;
    private PowerManager.WakeLock wakeLock;
    private volatile long pingMs = -1;
    // Receptor pede ressincronia ('R') ou eco some: transmissor percebe
    // e reenvia cabecalho+config+quadro-chave em vez de seguir cego
    // (v0.5: receptor caiu aos 41s e o celular so notou aos 76s).
    private volatile boolean resyncRequested = false;
    private volatile long lastEchoAt = 0;
    // v0.14 opcionais, todos desligados por padrao:
    private volatile boolean audioEnabled = false;   // som no receptor
    private volatile boolean touchEnabled = false;   // toque do receptor
    private volatile boolean wifiOnly = false;       // modo TV (Wi-Fi)
    private volatile DataOutputStream sessionOut = null;
    private volatile boolean audioConfigDirty = true;
    private final Object writeLock = new Object();
    private int lastBatteryWarn = 101;
    private android.widget.TextView stopBtnView = null;
    private volatile android.media.AudioRecord audioRecord = null;
    private volatile MediaCodec audioEncoder = null;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Net.initDiag(this);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown("parado pelo botao Parar");
            return START_NOT_STICKY;
        }
        // v0.13: com START_STICKY o sistema reiniciava o servico depois
        // da sessao com intent null (o token de captura nao sobrevive),
        // e o getIntExtra abaixo derrubava o app em loop. Sem intent de
        // inicio valido nao ha o que transmitir: encerra limpo.
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            Net.diag("transmissor: reinicio sem intent valido ignorado (startId=" + startId + ")");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        final String ip = intent.getStringExtra("ip");
        final int maxWidth = intent.getIntExtra("maxWidth", 1152);
        final int qualityMode = intent.getIntExtra("qualityMode", 1);
        final boolean black = intent.getBooleanExtra("black", true);
        int fpsExtra = intent.getIntExtra("fps", 30);
        final int fps = (fpsExtra == 24 || fpsExtra == 60) ? fpsExtra : 30;
        audioEnabled = intent.getBooleanExtra("audio", false);
        touchEnabled = intent.getBooleanExtra("touch", false);
        wifiOnly = intent.getBooleanExtra("wifiOnly", false);

        // Tipo microfone so quando o som opcional esta ligado (e a
        // permissao foi concedida): declarar sempre quebraria o
        // inicio pra quem nao quer som.
        if (Build.VERSION.SDK_INT >= 29) {
            int types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (audioEnabled) types |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(1, buildNotification("Transmitindo…"), types);
        } else {
            startForeground(1, buildNotification("Transmitindo…"));
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        try { projection = data == null ? null : mpm.getMediaProjection(resultCode, data); }
        catch (Exception e) { Net.diag("transmissor: captura recusada: " + e); projection = null; }
        if (projection == null) { toast("Não consegui capturar a tela."); stopForeground(true); stopSelf(); return START_NOT_STICKY; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { shutdown("MediaProjection parou (sistema)"); }
        }, null);

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexo:tx");
        wakeLock.acquire(4 * 60 * 60 * 1000L);

        running = true; stop = false;
        worker = new Thread(() -> runSender(ip, maxWidth, black, qualityMode, fps), "nexo-tx");
        worker.setPriority(Thread.MAX_PRIORITY);
        worker.start();
        // Nunca START_STICKY: a permissao de captura morre com o processo,
        // entao um reinicio automatico so traria intent null e crash.
        return START_NOT_STICKY;
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("nexo", "Nexo",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Intent stopI = new Intent(this, SenderService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopI,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "nexo") : new Notification.Builder(this);
        return b.setContentTitle("Nexo")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Parar", stopPi).build())
                .build();
    }

    private void toast(final String m) {
        new android.os.Handler(getMainLooper()).post(() ->
                Toast.makeText(this, m, Toast.LENGTH_LONG).show());
    }

    /** Coleta TODOS os candidatos da descoberta (cabo e Wi-Fi), não só o
     *  primeiro. Cada item: {ip, interfaceDoTablet}. Cabo vem primeiro. */
    private java.util.List<String[]> discoverCandidates() {
        java.util.LinkedHashMap<String, String> found = new java.util.LinkedHashMap<>();
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            ds.setSoTimeout(400);
            byte[] msg = "NEXO?".getBytes("UTF-8");
            java.util.List<Net.Iface> mine = Net.list();
            for (Net.Iface f : mine) {
                if (f.broadcast != null) {
                    try { ds.send(new DatagramPacket(msg, msg.length, f.broadcast,
                            MainActivity.DISCOVERY_PORT)); } catch (Exception ignored) {}
                }
            }
            try { ds.send(new DatagramPacket(msg, msg.length,
                    InetAddress.getByName("255.255.255.255"), MainActivity.DISCOVERY_PORT)); }
            catch (Exception ignored) {}
            long deadline = System.currentTimeMillis() + 1600;
            byte[] buf = new byte[512];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                try { ds.receive(pkt); } catch (java.net.SocketTimeoutException e) { continue; }
                String body = new String(pkt.getData(), 0, pkt.getLength(), "UTF-8");
                if (!body.startsWith("NEXO!")) continue;
                String src = pkt.getAddress().getHostAddress();
                if (src != null) found.putIfAbsent(src, "?");
                String rest = body.substring(5).trim();
                for (String part : rest.split(";")) {
                    String[] kv = part.split("=", 2);
                    if (kv.length == 2 && kv[1].contains("."))
                        found.put(kv[1].trim(), kv[0].trim());
                }
            }
        } catch (Exception e) {
            Net.diag("descoberta erro: " + e.getMessage());
        }
        java.util.List<Net.Iface> mine = Net.list();
        java.util.List<String[]> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, String> e : found.entrySet())
            out.add(new String[]{e.getKey(), e.getValue()});
        // Preferência: interface USB do tablet, depois mesma sub-rede do
        // nosso cabo, Wi-Fi por último.
        Collections.sort(out, (a, b) -> score(a, mine) - score(b, mine));
        return out;
    }

    private int score(String[] cand, java.util.List<Net.Iface> mine) {
        if (Net.isUsbName(cand[1])) return 0;
        for (Net.Iface f : mine) if (f.usb && Net.sameSubnet(cand[0], f)) return 1;
        for (Net.Iface f : mine) if (f.wifi && Net.sameSubnet(cand[0], f)) return 3;
        return 2;
    }

    /** Tenta conectar num candidato, forçando a saída pela interface da
     *  mesma sub-rede (cabo não pode vazar pro Wi-Fi). */
    private Socket tryConnect(String ip) {
        Socket sock = new Socket();
        try {
            sock.setTcpNoDelay(true);
            for (Net.Iface f : Net.list()) {
                if (Net.sameSubnet(ip, f)) {
                    try { sock.bind(new java.net.InetSocketAddress(f.ip, 0)); } catch (Exception ignored) {}
                    break;
                }
            }
            sock.connect(new java.net.InetSocketAddress(ip, MainActivity.PORT), 2500);
            return sock;
        } catch (Exception e) {
            Net.diag("conectar " + ip + " falhou: " + e.getMessage());
            try { sock.close(); } catch (Exception ignored) {}
            return null;
        }
    }

    private static final class Transport {
        Socket sock; Aoa.Streams cable; InputStream in; OutputStream out; String name = "";
        void close() {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            try { if (cable != null) cable.close(); } catch (Exception ignored) {}
        }
    }

    private Transport connectTransport(String ip, boolean allowWifi) {
        Transport t = new Transport();
        boolean manualIp = ip != null && !ip.isEmpty();
        if (!manualIp && !wifiOnly) {
            statsLine = "Conectando pelo cabo (AOA)… aceita as permissões USB";
            try { t.cable = Aoa.hostConnect(this, () -> !stop, 60000); }
            catch (Exception e) { Net.diag("AOA host erro: " + e); }
            if (t.cable != null) {
                t.name = "cabo USB (AOA)"; t.in = t.cable.in; t.out = t.cable.out;
                Net.diag("transporte conectado: " + t.name);
                return t;
            }
            if (!stop && allowWifi && !wifiOnly) {
                Net.diag("cabo nao conectou; Wi-Fi como ultimo recurso");
                toast("Cabo não conectou. Tentando Wi-Fi como último recurso…");
            }
        }
        if (!allowWifi || stop) return null;
        if (manualIp) {
            statsLine = "Conectando por Wi-Fi em " + ip + "…";
            t.sock = tryConnect(ip);
        }
        for (int attempt = 0; attempt < 5 && t.sock == null && !stop; attempt++) {
            statsLine = "Procurando o tablet por Wi-Fi… (" + (attempt + 1) + ")";
            java.util.List<String[]> cands = discoverCandidates();
            Net.diag("wifi rodada " + (attempt + 1) + " candidatos: " + cands.size());
            for (String[] c : cands) {
                if (stop) break;
                statsLine = "Tentando Wi-Fi " + c[0] + "…";
                Net.diag("tentando wifi " + c[0] + " via " + c[1]);
                t.sock = tryConnect(c[0]);
                if (t.sock != null) { Net.diag("conectado wifi em " + c[0]); break; }
            }
        }
        if (t.sock == null) return null;
        try {
            t.name = "Wi-Fi " + t.sock.getInetAddress().getHostAddress();
            t.in = t.sock.getInputStream(); t.out = t.sock.getOutputStream();
        } catch (Exception e) { Net.diag("wifi streams erro: " + e); t.close(); return null; }
        Net.diag("transporte conectado: " + t.name);
        return t;
    }

    private byte[] storedCsd = null;
    private byte[] encBuf = new byte[262144];
    static final int FRAME_HEADER_SIZE = 4 + 4 + 8 + 1 + 8 + 8; // magic,len,pts,flags,ping,pingReq = 33
    private final byte[] frameHeader = new byte[FRAME_HEADER_SIZE];
    private long writeMsSum = 0, writeMsMax = 0, writeCount = 0;
    private int currentBitrate = 0;

    private int thermalStatus() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                return pm.getCurrentThermalStatus();
            }
        } catch (Exception ignored) {}
        return -1;
    }
    private double batteryTempC() {
        try {
            Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) return bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
        } catch (Exception ignored) {}
        return -1;
    }


    private int batteryPct() {
        try {
            Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int level = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) return Math.round(level * 100f / scale);
            }
        } catch (Exception ignored) {}
        return -1;
    }
    private boolean batteryCharging() {
        try {
            Intent bi = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int st = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                return st == BatteryManager.BATTERY_STATUS_CHARGING
                        || st == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Exception ignored) {}
        return false;
    }
    private String sessionTokens() {
        return " bat=" + batteryPct() + " chg=" + (batteryCharging() ? 1 : 0)
                + " audio=" + (audioEnabled ? 1 : 0)
                + " touch=" + (touchEnabled ? 1 : 0);
    }
    /** Aviso de bateria baixa do celular: toast, notificacao, texto do
     *  botao central e token pro receptor mostrar na tela grande.
     *  Uma vez por faixa (20/15/10/5), sem spam. */
    private void checkBatteryWarning() {
        int pct = batteryPct();
        if (pct < 0) return;
        if (batteryCharging() && pct > 5) { lastBatteryWarn = 101; return; }
        int faixa = pct <= 5 ? 5 : pct <= 10 ? 10 : pct <= 15 ? 15 : pct <= 20 ? 20 : 101;
        if (faixa >= lastBatteryWarn) return;
        lastBatteryWarn = faixa;
        String msg = "Bateria do celular em " + pct + "%"
                + (batteryCharging() ? " (carregando)" : " e sem tomada")
                + ". Liga na tomada pra nao desligar no meio do jogo.";
        Net.diag("aviso bateria celular: " + pct + "% faixa=" + faixa);
        toast(msg);
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(1, buildNotification(msg));
        } catch (Exception ignored) {}
        new android.os.Handler(getMainLooper()).post(() -> {
            if (stopBtnView != null)
                stopBtnView.setText("Parar transmissão · bateria " + pct + "%");
        });
    }

    private static final class EncoderBox {
        MediaCodec codec; Surface surface; String profile;
    }

    /** Cria SOMENTE um encoder novo. Nao toca na projecao nem na tela
     *  virtual existente: o token do MediaProjection do Android atual
     *  so permite createVirtualDisplay uma vez (v0.10 caiu com
     *  SecurityException ao tentar recriar). Quem chama decide se e o
     *  encoder inicial ou uma troca dinamica com rollback. */
    private EncoderBox createEncoder(int w, int h, int bitrate, int fps) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            MediaCodec candidate = null;
            Surface candidateSurface = null;
            try {
                MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                try { fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR); } catch (Exception ignored) {}
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                try { fmt.setInteger(MediaFormat.KEY_CAPTURE_RATE, fps); } catch (Exception ignored) {}
                try { fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps); } catch (Exception ignored) {}
                try { fmt.setInteger("max-fps-to-encoder", fps); } catch (Exception ignored) {}
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
                try { fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); } catch (Exception ignored) {}
                if (attempt == 0) {
                    try { fmt.setInteger(MediaFormat.KEY_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline); } catch (Exception ignored) {}
                    try { fmt.setInteger(MediaFormat.KEY_LEVEL,
                            MediaCodecInfo.CodecProfileLevel.AVCLevel42); } catch (Exception ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    try { fmt.setInteger(MediaFormat.KEY_LATENCY, 0); } catch (Exception ignored) {}
                    try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    try { fmt.setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, fps); } catch (Exception ignored) {}
                }
                candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                candidate.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                candidateSurface = candidate.createInputSurface();
                candidate.start();
                EncoderBox box = new EncoderBox();
                box.codec = candidate;
                box.surface = candidateSurface;
                box.profile = attempt == 0 ? "Baseline" : "padrao";
                return box;
            } catch (Exception e) {
                last = e;
                Net.diag("createEncoder tentativa " + attempt + " falhou: " + e);
                try { if (candidate != null) { candidate.stop(); candidate.release(); } } catch (Exception ignored) {}
                try { if (candidateSurface != null) candidateSurface.release(); } catch (Exception ignored) {}
            }
        }
        throw last;
    }

    /** Setup inicial: unico createVirtualDisplay da sessao inteira. */
    private void setupEncoder(int w, int h, int bitrate, int fps, DisplayMetrics dm) throws Exception {
        EncoderBox box = createEncoder(w, h, bitrate, fps);
        try {
            vdisplay = projection.createVirtualDisplay("Nexo", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, box.surface, null, null);
            if (vdisplay == null) throw new IllegalStateException("VirtualDisplay nulo");
        } catch (Exception e) {
            try { box.codec.stop(); box.codec.release(); } catch (Exception ignored) {}
            try { box.surface.release(); } catch (Exception ignored) {}
            throw e;
        }
        encoder = box.codec;
        encoderSurface = box.surface;
        Net.diag("encoder " + w + "x" + h + " bitrate=" + bitrate + " CBR fpsAlvo=" + fps
                + " iframe=10s perfil=" + box.profile
                + " codec=" + encoder.getName() + " + tela virtual prontos");
    }

    /** Resolucao dinamica SEM recriar captura: encoder novo nasce ao
     *  lado, a MESMA VirtualDisplay muda de tamanho e de Surface, e so
     *  entao o encoder velho morre. Qualquer falha antes da troca
     *  mantem o velho intacto; falha durante a troca tenta rollback
     *  pra Surface/tamanho velhos. Retorna false sem derrubar sessao:
     *  quem chama desliga a resolucao dinamica e cai pra bitrate. */
    private boolean resizeEncoderSafely(int oldW, int oldH, int newW, int newH,
                                        int bitrate, int fps, DisplayMetrics dm) {
        if (projection == null || vdisplay == null || encoder == null || encoderSurface == null) {
            Net.diag("resolucao dinamica abortada: captura/encoder ausente; mantendo sessao");
            return false;
        }
        MediaCodec oldEncoder = encoder;
        Surface oldSurface = encoderSurface;
        EncoderBox box;
        try {
            box = createEncoder(newW, newH, bitrate, fps);
        } catch (Exception e) {
            Net.diag("resolucao dinamica abortada ao criar encoder novo: " + e
                    + "; encoder atual mantido");
            return false;
        }
        boolean surfaceSwapped = false;
        boolean resized = false;
        try {
            // Primeiro aponta a captura existente pra Surface nova e
            // depois redimensiona a mesma VirtualDisplay. Nunca chama
            // createVirtualDisplay de novo (token de uso unico).
            vdisplay.setSurface(box.surface);
            surfaceSwapped = true;
            vdisplay.resize(newW, newH, dm.densityDpi);
            resized = true;
        } catch (Exception e) {
            Net.diag("resolucao dinamica falhou na troca: " + e + "; tentando rollback");
            boolean rolledBack = true;
            try { vdisplay.setSurface(oldSurface); } catch (Exception rb) {
                rolledBack = false;
                Net.diag("rollback de Surface falhou: " + rb);
            }
            if (resized) {
                try { vdisplay.resize(oldW, oldH, dm.densityDpi); } catch (Exception rb) {
                    rolledBack = false;
                    Net.diag("rollback de tamanho falhou: " + rb);
                }
            }
            try { box.codec.stop(); box.codec.release(); } catch (Exception ignored) {}
            try { box.surface.release(); } catch (Exception ignored) {}
            Net.diag("resolucao dinamica " + (rolledBack
                    ? "cancelada com rollback; sessao segue no encoder atual"
                    : "cancelada; rollback parcial, sessao segue sem recriar captura"));
            return false;
        }
        // Troca confirmada: publica o novo e aposenta o velho.
        encoder = box.codec;
        encoderSurface = box.surface;
        storedCsd = null;
        try { oldEncoder.stop(); oldEncoder.release(); } catch (Exception ignored) {}
        try { oldSurface.release(); } catch (Exception ignored) {}
        Net.diag("resolucao dinamica aplicada na mesma VirtualDisplay: "
                + oldW + "x" + oldH + " -> " + newW + "x" + newH
                + " perfil=" + box.profile + " codec=" + encoder.getName());
        return true;
    }

    private void runSender(String ip, int maxWidth, boolean black, int qualityMode, int fps) {
        try { android.os.Process.setThreadPriority(-8); } catch (Exception ignored) {} // URGENT_DISPLAY
        try {
            Net.lastDiag = "";
            Net.diag("Nexo v0.16 transmissor (celular = host do cabo) modo=" + qualityMode + " fpsAlvo=" + fps);
            Net.diag("minhas interfaces:\n" + Net.describe());
            Net.diag(Aoa.describe(this));

            DisplayMetrics dm = getResources().getDisplayMetrics();
            int sw = dm.widthPixels, sh = dm.heightPixels;
            double scale = Math.min(1.0, (double) maxWidth / Math.max(sw, sh));
            int w = even((int) Math.round(sw * scale));
            int h = even((int) Math.round(sh * scale));

            int baseBitrate0 = qualityMode == 0 ? 2800000 : qualityMode == 2 ? 5000000 : 4000000;
            final int baseBitrate = fps == 60 ? baseBitrate0 * 13 / 10
                    : fps == 24 ? baseBitrate0 * 85 / 100 : baseBitrate0;
            currentBitrate = baseBitrate;
            setupEncoder(w, h, baseBitrate, fps, dm);
            Net.diag("opcionais: audio=" + audioEnabled + " toque=" + touchEnabled
                    + " wifiOnly(TV)=" + wifiOnly + " bateria=" + batteryPct() + "%");
            if (audioEnabled) startAudioThread();
            if (touchEnabled && TouchService.instance == null)
                toast("Toque do receptor ligado, mas o serviço de acessibilidade do Nexo "
                        + "não está ativo. Ativa em Configurações > Acessibilidade > Nexo.");

            boolean manualIp = ip != null && !ip.isEmpty();
            int session = 0, drops = 0;
            int dynStep = 0, lowBeats = 0;
            boolean dynResolutionDisabled = false;
            double thermalFactor = 1.0;
            boolean overlayShown = false;
            while (!stop) {
                session++;
                Transport t = connectTransport(ip, wifiOnly || manualIp || session == 1);
                if (t == null) {
                    if (stop) break;
                    // Reconexao automatica: cabo removido/voltou, tablet
                    // reabriu, TV entrou na rede: espera e tenta de novo
                    // sem o Christian apertar nada. Parar continua no
                    // botao central, na notificacao e no app.
                    statsLine = wifiOnly ? "Procurando a TV/tablet no Wi-Fi…"
                            : "Esperando o cabo voltar… reconecta sozinho";
                    Net.diag("sem transporte na sessao " + session
                            + "; esperando pra reconectar sozinho");
                    try { Thread.sleep(1500); } catch (Exception ignored) {}
                    session--;
                    continue;
                }
                long sessionStart = System.currentTimeMillis();
                long frames = 0, bytes = 0;
                final boolean[] sessionAlive = {true};
                try {
                    final InputStream fin = t.in;
                    Thread pingReader = new Thread(() -> {
                        try {
                            DataInputStream pin = new DataInputStream(fin);
                            while (!stop && sessionAlive[0]) {
                                int ty = pin.readByte();
                                if (ty == 'P') {
                                    long sent = pin.readLong();
                                    pingMs = Math.max(0, (System.nanoTime() - sent) / 2 / 1000000);
                                    lastEchoAt = System.currentTimeMillis();
                                } else if (ty == 'T') {
                                    int act = pin.readByte();
                                    float tx = pin.readFloat();
                                    float ty2 = pin.readFloat();
                                    lastEchoAt = System.currentTimeMillis();
                                    if (touchEnabled && TouchService.instance != null)
                                        TouchService.instance.inject(act, tx, ty2);
                                } else if (ty == 'R') {
                                    // Receptor (re)abriu o canal ou perdeu
                                    // a sincronia: pede cabecalho novo.
                                    resyncRequested = true;
                                    lastEchoAt = System.currentTimeMillis();
                                    Net.diag("receptor pediu ressincronia (R)");
                                }
                            }
                        } catch (Exception e) {
                            if (sessionAlive[0] && !stop)
                                Net.diag("leitor de eco parou: " + e);
                        }
                    }, "nexo-ping-rx");
                    pingReader.setDaemon(true);
                    pingReader.start();

                    // Cabo: sem BufferedOutputStream (copia extra + flush
                    // por quadro). Wi-Fi mantem buffer pequeno.
                    DataOutputStream out = new DataOutputStream(t.cable != null ? t.out
                            : new java.io.BufferedOutputStream(t.out, 16384));
                    out.writeBytes("NEXO1 " + w + " " + h + " " + fps + sessionTokens() + "\n");
                    sessionOut = out;
                    audioConfigDirty = true;
                    out.flush();
                    Net.diag("sessao " + session + " cabecalho enviado via " + t.name);
                    if (storedCsd != null) writeFrame(out, storedCsd, 0, 2);
                    // Quadro-chave novo pra sessao (re)comecar limpa.
                    try {
                        android.os.Bundle req = new android.os.Bundle();
                        req.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        encoder.setParameters(req);
                    } catch (Exception ignored) {}
                    if (!overlayShown) {
                        if (black) showBlackOverlay();
                        showStopOverlay();
                        overlayShown = true;
                    }
                    toast("Transmitindo via " + t.name + ". Abre o jogo e joga olhando pra tela grande.");

                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    long lastTick = System.currentTimeMillis(), lastFrames = 0, lastBytes = 0;
                    long lastBeat = System.currentTimeMillis(); long lastBeatFrames = 0;
                    long lastWrite = System.currentTimeMillis();
                    boolean firstFrame = true;
                    lastEchoAt = System.currentTimeMillis();
                    long lastResync = 0, lastHeader = System.currentTimeMillis();
                    while (!stop) {
                        long nowChk = System.currentTimeMillis();
                        long echoAge = nowChk - lastEchoAt;
                        // Eco sumiu de vez: sessao morta, reconecta em
                        // vez de escrever no vazio por dezenas de segundos.
                        if (echoAge > 4000 && nowChk - sessionStart > 6000)
                            throw new java.io.IOException("eco do receptor sumiu ha "
                                    + echoAge + "ms; reiniciando sessao");
                        boolean periodic = nowChk - lastHeader >= 30000;
                        if ((resyncRequested || periodic || echoAge > 1800)
                                && nowChk - lastResync >= 2000
                                && nowChk - sessionStart > 1500) {
                            // Cabecalho de sessao periodico / sob pedido:
                            // quem reabriu o canal no meio do fluxo acha
                            // a marca, recebe config e quadro-chave novo.
                            resyncRequested = false;
                            lastResync = nowChk; lastHeader = nowChk;
                            byte[] hdr = (w + " " + h + " " + fps + sessionTokens()).getBytes("UTF-8");
                            writeFrame(out, hdr, 0, 8);
                            if (storedCsd != null) writeFrame(out, storedCsd, 0, 2);
                            try {
                                android.os.Bundle rq = new android.os.Bundle();
                                rq.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                                encoder.setParameters(rq);
                            } catch (Exception ignored) {}
                            lastWrite = nowChk;
                            Net.diag("ressincronia enviada (cabecalho+config+chave)"
                                    + " motivo=" + (periodic ? "periodica"
                                    : echoAge > 1800 ? "eco sumiu " + echoAge + "ms" : "pedido R"));
                        }
                        int idx = encoder.dequeueOutputBuffer(info, 15000);
                        if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            MediaFormat of = encoder.getOutputFormat();
                            ByteBuffer csd0 = of.getByteBuffer("csd-0");
                            ByteBuffer csd1 = of.getByteBuffer("csd-1");
                            if (csd0 != null) {
                                int total = csd0.remaining() + (csd1 != null ? csd1.remaining() : 0);
                                byte[] csd = new byte[total];
                                csd0.get(csd, 0, csd0.remaining());
                                if (csd1 != null) csd1.get(csd, total - csd1.remaining(), csd1.remaining());
                                storedCsd = csd;
                                writeFrame(out, csd, 0, 2);
                                lastWrite = System.currentTimeMillis();
                            }
                            continue;
                        }
                        if (idx < 0) {
                            // Tela parada = encoder calado. Keepalive pra
                            // sessao nao parecer morta dos dois lados.
                            if (System.currentTimeMillis() - lastWrite >= 1000) {
                                writeFrame(out, new byte[0], 0, 4);
                                lastWrite = System.currentTimeMillis();
                            }
                            continue;
                        }
                        ByteBuffer buf = encoder.getOutputBuffer(idx);
                        if (encBuf.length < info.size) encBuf = new byte[info.size];
                        buf.position(info.offset);
                        buf.get(encBuf, 0, info.size);
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        encoder.releaseOutputBuffer(idx, false);
                        if (info.size == 0) continue;
                        long wr0 = System.nanoTime();
                        writeFrame(out, encBuf, info.size, info.presentationTimeUs, key ? 1 : 0);
                        long wrMs = (System.nanoTime() - wr0) / 1000000;
                        writeMsSum += wrMs; writeMsMax = Math.max(writeMsMax, wrMs); writeCount++;
                        lastWrite = System.currentTimeMillis();
                        if (firstFrame) {
                            firstFrame = false;
                            Net.diag("sessao " + session + " primeiro quadro enviado ("
                                    + info.size + " bytes, chave=" + key + ")");
                        }
                        frames++; bytes += info.size;
                        long now = System.currentTimeMillis();
                        if (now - lastTick >= 1000) {
                            double dt = (now - lastTick) / 1000.0;
                            statsLine = String.format(Locale.US, "%s · %.0f fps · %.1f Mbps · atraso ~%s", t.name,
                                    (frames - lastFrames) / dt, (bytes - lastBytes) * 8 / dt / 1e6,
                                    pingMs >= 0 ? pingMs + " ms" : "—");
                            lastTick = now; lastFrames = frames; lastBytes = bytes;
                            if (now - lastBeat >= 5000) {
                                long beatStart = lastBeat;
                                lastBeat = now;
                                int thermal = thermalStatus();
                                double tempC = batteryTempC();
                                double fpsReal = (frames - lastBeatFrames)
                                        / Math.max(0.001, (now - beatStart) / 1000.0);
                                lastBeatFrames = frames;
                                // v0.9: termico ficou em 2 (moderado) e temp
                                // 43C, mas o corte era >=3: nunca disparou e
                                // o fps caiu de 30 pra 13-18 com escrita
                                // travando dezenas de ms. Agora moderado ja
                                // reduz, com histerese pra nao oscilar.
                                if (thermal >= 4 || tempC >= 46) thermalFactor = 0.35;
                                else if (thermal >= 3 || tempC >= 44) thermalFactor = 0.5;
                                else if (thermal >= 2 || tempC >= 42) thermalFactor = 0.7;
                                else if (thermal <= 1 && tempC < 40) thermalFactor = 1.0;
                                double dynFactor = dynStep >= 2 ? 0.5 : dynStep == 1 ? 0.7
                                        : dynResolutionDisabled ? 0.7 : 1.0;
                                int want = (int) Math.round(baseBitrate * thermalFactor * dynFactor);
                                if (Math.abs(want - currentBitrate) > baseBitrate / 20) {
                                    currentBitrate = want;
                                    try { android.os.Bundle bp = new android.os.Bundle();
                                        bp.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, want);
                                        encoder.setParameters(bp); } catch (Exception ignored) {}
                                    Net.diag("bitrate adaptativo -> " + want
                                            + " (termico=" + thermal + " temp=" + tempC
                                            + "C fator=" + thermalFactor + " dynStep=" + dynStep + ")");
                                }
                                // Resolucao dinamica: quente + fps baixo
                                // sustentado (2 batimentos = ~10s) tenta
                                // descer um degrau (x0.8) reutilizando a
                                // MESMA VirtualDisplay (resize+setSurface).
                                // Se qualquer passo falhar, a sessao NAO
                                // cai: desliga esta funcao e o alivio passa
                                // a ser so bitrate adaptativo.
                                if (!dynResolutionDisabled
                                        && (thermal >= 2 || tempC >= 43) && fpsReal < fps * 0.7
                                        && dynStep < 2 && !stop) {
                                    if (++lowBeats >= 2) {
                                        lowBeats = 0;
                                        int nextStep = dynStep + 1;
                                        int nw = even((int) Math.round(w * 0.8));
                                        int nh = even((int) Math.round(h * 0.8));
                                        int nextBitrate = (int) Math.round(baseBitrate * thermalFactor
                                                * (nextStep >= 2 ? 0.5 : 0.7));
                                        Net.diag("resolucao dinamica degrau " + nextStep
                                                + " tentando: " + w + "x" + h + " -> " + nw + "x" + nh
                                                + " (temp=" + tempC + "C termico=" + thermal
                                                + " fpsReal=" + String.format(Locale.US, "%.1f", fpsReal) + ")");
                                        boolean resizedOk = false;
                                        try {
                                            resizedOk = resizeEncoderSafely(w, h, nw, nh,
                                                    nextBitrate, fps, dm);
                                        } catch (Exception e) {
                                            // Ultima linha de defesa: adaptacao
                                            // jamais pode derrubar a sessao.
                                            Net.diag("resolucao dinamica excecao contida: " + e
                                                    + "; sessao mantida");
                                        }
                                        if (resizedOk) {
                                            dynStep = nextStep;
                                            w = nw; h = nh;
                                            currentBitrate = nextBitrate;
                                            try {
                                                byte[] hdr2 = (w + " " + h + " " + fps + sessionTokens()).getBytes("UTF-8");
                                                writeFrame(out, hdr2, 0, 8);
                                                android.os.Bundle rq2 = new android.os.Bundle();
                                                rq2.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                                                encoder.setParameters(rq2);
                                                lastWrite = System.currentTimeMillis();
                                            } catch (Exception e) {
                                                Net.diag("aviso de nova resolucao falhou: " + e
                                                        + "; ressincronia periodica cobre");
                                                resyncRequested = true;
                                            }
                                        } else {
                                            dynResolutionDisabled = true;
                                            int fallbackBitrate = (int) Math.round(
                                                    baseBitrate * thermalFactor * 0.7);
                                            if (fallbackBitrate < currentBitrate) {
                                                currentBitrate = fallbackBitrate;
                                                try { android.os.Bundle bp = new android.os.Bundle();
                                                    bp.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,
                                                            fallbackBitrate);
                                                    encoder.setParameters(bp);
                                                } catch (Exception ignored) {}
                                            }
                                            Net.diag("resolucao dinamica desligada nesta sessao; "
                                                    + "fallback somente bitrate=" + currentBitrate
                                                    + ", sessao continua em " + w + "x" + h);
                                        }
                                    }
                                } else lowBeats = 0;
                                checkBatteryWarning();
                                try {
                                    // Token de bateria pro receptor a cada
                                    // batimento (5s): aviso na tela grande
                                    // antes de o celular apagar.
                                    byte[] infoHdr = (w + " " + h + " " + fps
                                            + sessionTokens()).getBytes("UTF-8");
                                    writeFrame(out, infoHdr, 0, 8);
                                } catch (Exception ignored) {}
                                Net.diag(String.format(Locale.US,
                                        "transmissor vivo: sessao %d, %d quadros via %s fpsAlvo=%d fpsReal=%.1f temp=%.1fC termico=%d bitrateAtual=%d escritaMedia=%.1fms escritaMax=%dms",
                                        session, frames, t.name, fps, fpsReal, tempC, thermal, currentBitrate,
                                        writeCount > 0 ? (double) writeMsSum / writeCount : 0, writeMsMax));
                                writeMsSum = 0; writeMsMax = 0; writeCount = 0;
                            }
                        }
                    }
                } catch (Exception e) {
                    drops++;
                    long dur = System.currentTimeMillis() - sessionStart;
                    Net.diag("sessao " + session + " CAIU via " + t.name + " apos " + dur
                            + "ms, " + frames + " quadros, " + bytes + " bytes. Motivo: " + e);
                    if (!stop) {
                        if (frames > 30) drops = 1; // sessao boa reseta a contagem
                        toast("Transmissão caiu. Reconectando sozinha…");
                        statsLine = "Reconectando sozinha…";
                    }
                } finally {
                    sessionAlive[0] = false;
                    if (sessionOut != null) sessionOut = null;
                    t.close();
                }
                if (stop) break;
                // Espera curta e reconecta mantendo captura/encoder vivos.
                try { Thread.sleep(1200); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Net.diag("transmissor erro fatal: " + e);
            if (!stop) toast("Transmissão caiu: " + e.getMessage() + ". Tela restaurada.");
        } finally {
            shutdown(stop ? "fim do transmissor" : "transmissor encerrou");
        }
    }

    static final int FRAME_MAGIC = 0x4E584631; // "NXF1" em cada quadro

    private void writeFrame(DataOutputStream out, byte[] data, long ptsUs, int flags) throws Exception {
        writeFrame(out, data, data.length, ptsUs, flags);
    }
    private void writeFrame(DataOutputStream out, byte[] data, int len, long ptsUs, int flags) throws Exception {
        // Cabecalho montado num array reutilizado: 2 writes por quadro
        // em vez de 7 chamadas DataOutput + flush.
        // Video e audio (opcional) escrevem no mesmo canal: trava pra
        // os quadros nao se misturarem no meio.
        synchronized (writeLock) {
            ByteBuffer hb = ByteBuffer.wrap(frameHeader);
            hb.putInt(FRAME_MAGIC); hb.putInt(len); hb.putLong(ptsUs);
            hb.put((byte) flags); hb.putLong(pingMs); hb.putLong(System.nanoTime());
            out.write(frameHeader, 0, FRAME_HEADER_SIZE);
            if (len > 0) out.write(data, 0, len);
            out.flush();
        }
    }


    /** Som opcional no receptor (v0.14, desligado por padrao): captura
     *  o audio de reproducao do celular (AudioPlaybackCapture, Android
     *  10+), comprime AAC 96 kbps estereo e manda em quadros proprios
     *  (flag 16 dados, 32 config) pelo mesmo canal. Falha aqui NUNCA
     *  derruba o video: registra, avisa e a sessao segue muda.
     *  Limites honestos: app/jogo pode bloquear a captura do audio
     *  dele; sem permissao de microfone o Android nao entrega nada. */
    private void startAudioThread() {
        Thread t = new Thread(() -> {
            android.media.AudioRecord record = null;
            MediaCodec aenc = null;
            try {
                if (Build.VERSION.SDK_INT < 29 || projection == null) {
                    Net.diag("audio opcional indisponivel: Android <10 ou sem captura");
                    toast("Som no receptor precisa de Android 10+. Vídeo segue sem som.");
                    return;
                }
                android.media.AudioPlaybackCaptureConfiguration cfg =
                        new android.media.AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(android.media.AudioAttributes.USAGE_UNKNOWN)
                                .build();
                android.media.AudioFormat af = new android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48000)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = android.media.AudioRecord.getMinBufferSize(48000,
                        android.media.AudioFormat.CHANNEL_IN_STEREO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT);
                record = new android.media.AudioRecord.Builder()
                        .setAudioFormat(af)
                        .setBufferSizeInBytes(Math.max(minBuf * 2, 32768))
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
                if (record.getState() != android.media.AudioRecord.STATE_INITIALIZED)
                    throw new IllegalStateException("AudioRecord nao inicializou (permissao?)");
                MediaFormat fmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, 96000);
                fmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                aenc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                aenc.start();
                audioEncoder = aenc;
                audioRecord = record;
                record.startRecording();
                Net.diag("audio opcional ligado: AAC 48kHz estereo 96kbps codec="
                        + aenc.getName());
                byte[] pcm = new byte[4096];
                byte[] aacBuf = new byte[16384];
                byte[] audioCsd = null;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long audioFrames = 0;
                while (!stop) {
                    int n = record.read(pcm, 0, pcm.length);
                    if (n > 0) {
                        int idx = aenc.dequeueInputBuffer(5000);
                        if (idx >= 0) {
                            ByteBuffer ib = aenc.getInputBuffer(idx);
                            ib.clear();
                            ib.put(pcm, 0, Math.min(n, ib.capacity()));
                            aenc.queueInputBuffer(idx, 0, Math.min(n, ib.capacity()),
                                    System.nanoTime() / 1000, 0);
                        }
                    }
                    int oidx;
                    while ((oidx = aenc.dequeueOutputBuffer(info, 0)) >= 0) {
                        ByteBuffer ob = aenc.getOutputBuffer(oidx);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            audioCsd = new byte[info.size];
                            ob.position(info.offset);
                            ob.get(audioCsd, 0, info.size);
                            audioConfigDirty = true;
                        } else if (info.size > 0) {
                            DataOutputStream out = sessionOut;
                            if (out != null) {
                                try {
                                    if (audioConfigDirty && audioCsd != null) {
                                        // config: taxa(4) canais(1) csd
                                        byte[] cfgPkt = new byte[5 + audioCsd.length];
                                        ByteBuffer.wrap(cfgPkt).putInt(48000).put((byte) 2);
                                        System.arraycopy(audioCsd, 0, cfgPkt, 5, audioCsd.length);
                                        writeFrame(out, cfgPkt, info.presentationTimeUs, 32);
                                        audioConfigDirty = false;
                                    }
                                    if (aacBuf.length < info.size) aacBuf = new byte[info.size];
                                    ob.position(info.offset);
                                    ob.get(aacBuf, 0, info.size);
                                    writeFrame(out, aacBuf, info.size,
                                            info.presentationTimeUs, 16);
                                    if (++audioFrames == 1)
                                        Net.diag("primeiro quadro de audio enviado");
                                } catch (Exception e) {
                                    // Sessao caiu: descarta audio ate reconectar.
                                    audioConfigDirty = true;
                                }
                            }
                        }
                        aenc.releaseOutputBuffer(oidx, false);
                    }
                }
            } catch (Exception e) {
                Net.diag("audio opcional falhou (video continua): " + e);
                if (!stop) toast("Som no receptor não ligou (" + e.getMessage()
                        + "). Vídeo continua; som fica no celular.");
            } finally {
                if (audioRecord == record) audioRecord = null;
                if (audioEncoder == aenc) audioEncoder = null;
                try { if (record != null) { record.stop(); record.release(); } } catch (Exception ignored) {}
                try { if (aenc != null) { aenc.stop(); aenc.release(); } } catch (Exception ignored) {}
            }
        }, "nexo-audio-tx");
        t.setDaemon(true);
        t.start();
    }

    private int even(int v) { return Math.max(2, v - (v % 2)); }

    /** Tela preta sem root: camada preta por cima de tudo (toque atravessa),
     *  o sistema continua achando que a tela esta acesa e o jogo nao pausa. */
    private void showBlackOverlay() {
        new android.os.Handler(getMainLooper()).post(() -> {
            try {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                View v = new View(this); // View pura: mais barata que TextView na composicao
                v.setBackgroundColor(Color.BLACK);
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        PixelFormat.OPAQUE);
                p.gravity = Gravity.TOP | Gravity.START;
                p.screenBrightness = 0.01f;
                wm.addView(v, p);
                blackOverlay = v;
                Net.diag("tela preta aplicada (overlay)");
            } catch (Exception e) {
                toast("Não consegui escurecer a tela, transmitindo com ela acesa.");
            }
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Botão "Parar transmissão" no meio da tela do celular, por cima
     *  da tela preta. Janela pequena (wrap) e tocável só no botão: o
     *  resto do toque atravessa pro jogo. FLAG_SECURE pra ele não
     *  entrar na captura e aparecer no tablet. */
    private void showStopOverlay() {
        new android.os.Handler(getMainLooper()).post(() -> {
            try {
                WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                android.widget.TextView btn = new android.widget.TextView(this);
                btn.setText("Parar transmissão");
                btn.setTextSize(17);
                btn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                btn.setTextColor(Color.BLACK);
                btn.setGravity(Gravity.CENTER);
                android.graphics.drawable.GradientDrawable bgd =
                        new android.graphics.drawable.GradientDrawable();
                bgd.setColor(Color.WHITE);
                bgd.setCornerRadius(dp(30));
                btn.setBackground(bgd);
                btn.setPadding(dp(28), dp(16), dp(28), dp(16));
                btn.setOnClickListener(v -> shutdown("parado pelo botao central Parar transmissão"));
                stopBtnView = btn;
                int type = Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_SECURE
                                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                        PixelFormat.TRANSLUCENT);
                p.gravity = Gravity.CENTER;
                wm.addView(btn, p);
                stopOverlay = btn;
                Net.diag("botao central Parar transmissão aplicado (overlay)");
            } catch (Exception e) {
                Net.diag("botao central nao aplicado: " + e);
                toast("Não consegui mostrar o botão Parar na tela; usa a notificação.");
            }
        });
    }

    private void hideBlackOverlay() {
        new android.os.Handler(getMainLooper()).post(() -> {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (stopOverlay != null) {
                try { wm.removeView(stopOverlay); } catch (Exception ignored) {}
                stopOverlay = null;
            }
            if (blackOverlay != null) {
                try { wm.removeView(blackOverlay); } catch (Exception ignored) {}
                blackOverlay = null;
            }
        });
    }

    private synchronized void shutdown(String reason) {
        Net.diag("transmissor parando: " + reason);
        if (!running && projection == null) { stopSelf(); return; }
        stop = true;
        running = false;
        try { if (audioRecord != null) audioRecord.stop(); } catch (Exception ignored) {}
        statsLine = "";
        hideBlackOverlay();
        try { if (vdisplay != null) vdisplay.release(); } catch (Exception ignored) {}
        vdisplay = null;
        try { if (encoder != null) { encoder.stop(); encoder.release(); } } catch (Exception ignored) {}
        encoder = null;
        try { if (encoderSurface != null) encoderSurface.release(); } catch (Exception ignored) {}
        encoderSurface = null;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        stopForeground(true);
        stopSelf();
    }

    @Override public void onDestroy() {
        shutdown("servico destruido pelo sistema");
        super.onDestroy();
    }
}
