package com.christian.nexo;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.graphics.SurfaceTexture;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Locale;

/** Nexo v0.22: espelha a tela do celular pro tablet pelo cabo USB
 *  (vinculo USB = rede direta), H.264 por hardware, sem buffer.
 *  Visual no exato estilo do Frogg: preto e branco, pilulas, mascote. */
public class MainActivity extends Activity {
    static final int PORT = 47821;
    static final int DISCOVERY_PORT = 47822;
    private static boolean splashShown = false;

    private boolean dark;
    private int themeMode = 0; // 0 sistema, 1 claro, 2 escuro (salvo, igual Frogg)
    private int bg, fg, muted, cardBg, chipSelBg, chipSelFg;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean transmitMode = true;
    private int maxWidth = 1152; private int qualityMode = 1; // 0 fresco 1 equilibrado 2 nitido
    private boolean blackScreen = true;
    private int fpsTarget = 30; // 24, 30 ou 60 (salvo)
    // v0.14 opcionais (desligados por padrao, escolha salva):
    private boolean audioToRx = false;   // som no receptor
    private boolean touchToTx = false;   // toque do receptor no celular
    private boolean wifiOnlyTv = false;  // modo TV: Wi-Fi em vez de cabo
    private boolean touchSend = false;   // receptor: enviar toque

    private TextView statusView, statsView, modeTx, modeRx, res720, res540, resNitido, blackChip, startBtn;
    private TextView updateBtn;
    private TextView themeSystem, themeLight, themeDark;
    private boolean checkingUpdate = false;
    // static: recriar a Activity nao pode liberar um 2o download em paralelo.
    private static boolean downloadingUpdate = false;
    private boolean awaitingInstallPermission = false;
    private File pendingUpdateFile;
    private String APP_VERSION = "0.30";
    // Teto absoluto do APK de atualizacao (o Nexo tem ~1 MB).
    private static final long MAX_UPDATE_BYTES = 5L * 1024 * 1024;
    private static final String UPDATE_API =
            "https://api.github.com/repos/thianmatos/Nexo/releases/latest";
    private TextView fps24, fps30, fps60;
    private TextView audioChip, touchChip, wifiTvChip, touchSendChip;
    private EditText ipField;
    private LinearLayout txBox, rxBox;
    private FrameLayout rootFrame;
    private View homeView;

    // Receptor
    private volatile boolean receiving = false;
    private Thread rxThread;
    private TextureView rxSurface;
    private FrameLayout rxFrame, rxClip;
    private TextView aspectStretch, aspectOriginal, aspectCrop, aspectCycle;
    private TextView rxStopBtn;
    private boolean hudVisible = true;
    // 0=esticar/preencher, 1=original (letterbox), 2=cortar p/ 16:9
    private int aspectMode = 1;
    private volatile int rxVideoW = 0, rxVideoH = 0;
    private volatile android.view.Surface rxSurf;
    private TextView rxStats;
    private volatile long rxFrames = 0, rxBytes = 0, rxDropped = 0, rxRendered = 0, rxRenderDropped = 0;
    private volatile long rxPingMs = -1;
    private volatile String rxTransport = "";
    private final java.util.concurrent.atomic.AtomicBoolean rxBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    // v0.12: sessao que cai nao pode travar o app. Geracao invalida
    // threads/callbacks velhos; estado honesto na tela (esperando /
    // recebendo / caiu esperando reconectar); watchdog declara a
    // queda mesmo se a leitura do cabo nunca devolver erro.
    private volatile int rxGeneration = 0;
    private volatile int rxState = 0; // 0 esperando, 1 recebendo, 2 caiu
    private volatile long rxLastActivityMs = 0;
    private volatile MediaCodec currentDecoder = null;
    private volatile SurfaceTexture rxSurfaceTexture = null;
    private volatile java.util.concurrent.CountDownLatch decoderCleanupLatch = null;
    private volatile ServerSocket rxServer = null;
    // v0.14: bateria dos dois lados, audio opcional, toque opcional
    private TextView rxWarn;
    private volatile int senderBattery = -1;
    private volatile boolean senderCharging = false;
    private volatile SessionWriter currentWriter = null;
    private volatile long lastTouchSent = 0;
    private boolean touchForwarding = false;
    private volatile DatagramSocket rxDiscovery = null;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        try { APP_VERSION = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception ignored) {}
        // Antes de qualquer limpeza de pendentes: se esta abertura e
        // a primeira depois de uma atualizacao, avisa uma vez so.
        UpdateNotify.checkOnLaunch(this);
        Net.initDiag(this);
        cleanupUpdateCache();
        aspectMode = getSharedPreferences("nexo", MODE_PRIVATE).getInt("aspect", 1);
        qualityMode = getSharedPreferences("nexo", MODE_PRIVATE).getInt("quality", 1);
        fpsTarget = getSharedPreferences("nexo", MODE_PRIVATE).getInt("fps", 30);
        if (fpsTarget != 24 && fpsTarget != 60) fpsTarget = 30;
        android.content.SharedPreferences prefs = getSharedPreferences("nexo", MODE_PRIVATE);
        audioToRx = prefs.getBoolean("audioToRx", false);
        touchToTx = prefs.getBoolean("touchToTx", false);
        wifiOnlyTv = prefs.getBoolean("wifiOnlyTv", false);
        touchSend = prefs.getBoolean("touchSend", false);
        themeMode = prefs.getInt("tema", 0);
        if (themeMode < 0 || themeMode > 2) themeMode = 0;
        maxWidth = qualityMode == 0 ? 960 : qualityMode == 2 ? 1280 : 1152;
        applyTheme();
        homeView = buildUi();
        rootFrame = new FrameLayout(this);
        rootFrame.addView(homeView);
        setContentView(rootFrame);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
        }
        if (!splashShown) { splashShown = true; showSplash(); }
        if (!getSharedPreferences("nexo", MODE_PRIVATE).getBoolean("welcomeSeen", false)) {
            handler.postDelayed(this::showWelcome, 1750);
        }
        if (startBtn != null) startBtn.requestFocus();
        handleAccessoryIntent(getIntent());
        handler.postDelayed(this::refreshSenderState, 600);
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 7)
            UpdateNotify.onNotificationPermissionResult(this,
                    grantResults.length > 0
                            && grantResults[0] == PackageManager.PERMISSION_GRANTED);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAccessoryIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        // Depois de instalar (ou cancelar), revalida o APK pendente:
        // se ja estamos na versao dele ou acima, apaga e nunca mais
        // oferece a mesma atualizacao (anti-loop do NV-CAT).
        refreshUpdateButton();
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false;
            if (canInstallPackages() && pendingDownloadedApk() != null)
                launchUpdateInstaller();
            else if (pendingDownloadedApk() != null)
                Toast.makeText(this, "Atualização baixada. Toque em Instalar atualização quando permitir.", Toast.LENGTH_LONG).show();
        }
    }

    /** O celular (host) colocou este aparelho em modo acessório: somos o
     *  receptor. Entra em Receber sozinho se ainda não estiver. */
    private void handleAccessoryIntent(Intent intent) {
        if (intent != null && android.hardware.usb.UsbManager
                .ACTION_USB_ACCESSORY_ATTACHED.equals(intent.getAction())) {
            Net.diag("acessorio AOA anexado (intent), receiving=" + receiving
                    + (receiving ? " (ignorado, ja recebendo)" : ": entrando em Receber"));
            if (!receiving) { setMode(false); startReceiving(); }
        }
    }

    private void applyTheme() {
        boolean systemDark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        dark = themeMode == 2 || (themeMode == 0 && systemDark);
        bg = dark ? Color.BLACK : Color.WHITE;
        fg = dark ? Color.WHITE : Color.BLACK;
        muted = dark ? Color.rgb(170, 170, 170) : Color.rgb(100, 100, 100);
        cardBg = dark ? Color.rgb(28, 28, 28) : Color.rgb(242, 242, 242);
        chipSelBg = dark ? Color.WHITE : Color.BLACK;
        chipSelFg = dark ? Color.BLACK : Color.WHITE;
    }

    /** Abertura igual ao Frogg: mascote surge, nome (PNG dele) entra embaixo, menor. */
    private void showSplash() {
        final FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        frame.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // Tamanho visual normal, igual ao celular. Em paisagem baixa,
        // encolhe so o necessario para nao sobrepor o logo de baixo;
        // nunca cresce em tablet/TV. Quem se adapta a tela e a
        // resolucao do PNG (artImage), nao o tamanho na tela.
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float widthDp = dm.widthPixels / dm.density;
        float heightDp = dm.heightPixels / dm.density;
        float fit = Math.min(1f, Math.min((widthDp - 48f) / 200f,
                (heightDp - 32f) / 395f));
        fit = Math.max(0.55f, fit);
        int splashMascotDp = Math.round(artDp(200, 200) * fit);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                splashMascotDp, splashMascotDp);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(splashMascotDp), dp(splashMascotDp));
        mp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(mascot, mp);

        int splashNomeDp = Math.round(artDp(150, 150) * fit);
        ImageView nome = artImage(dark ? R.drawable.nome_escuro : R.drawable.nome_claro,
                splashNomeDp, 0);
        // Nome menor que o mascote, como pedido.
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(splashNomeDp), LinearLayout.LayoutParams.WRAP_CONTENT);
        np.gravity = Gravity.CENTER_HORIZONTAL;
        np.setMargins(0, dp(6), 0, 0);
        col.addView(nome, np);

        int creditDp = Math.round(artDp(92, 92) * fit);
        ImageView credit = artImage(dark ? R.drawable.logo_thianmatos_escuro : R.drawable.logo_thianmatos_claro,
                creditDp, 0);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(creditDp), FrameLayout.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        cp.setMargins(0, 0, 0, dp(24));
        frame.addView(credit, cp);

        mascot.setAlpha(0f); mascot.setScaleX(0.82f); mascot.setScaleY(0.82f);
        mascot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(550).start();
        nome.setAlpha(0f); nome.setTranslationY(dp(18));
        nome.animate().alpha(1f).translationY(0f).setStartDelay(280).setDuration(500).start();
        credit.setAlpha(0f);
        credit.animate().alpha(1f).setStartDelay(560).setDuration(450).start();

        rootFrame.addView(frame, new FrameLayout.LayoutParams(-1, -1));
        handler.postDelayed(() -> frame.animate().alpha(0f).setDuration(350)
                .withEndAction(() -> rootFrame.removeView(frame)).start(), 1650);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** Arte exata do Christian, reamostrada para os pixels reais da tela.
     *  Os PNGs ficam em drawable-nodpi para o Android nao aplicar uma
     *  escala de densidade generica; aqui decodificamos sem escala e
     *  reduzimos em etapas (ou ampliamos com filtro) ate o tamanho final
     *  em pixels deste aparelho (celular, tablet ou TV). Isso evita o
     *  serrilhado de deixar o ImageView/GPU esticar a imagem original. */
    private ImageView artImage(int resId, int widthDp, int heightDp) {
        ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int targetW = Math.max(1, dp(widthDp));
        int targetH = heightDp > 0 ? Math.max(1, dp(heightDp)) : 0;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inScaled = false;
            Bitmap src = BitmapFactory.decodeResource(getResources(), resId, opts);
            if (src == null) { iv.setImageResource(resId); return iv; }
            float ratio = Math.min((float) targetW / src.getWidth(),
                    targetH > 0 ? (float) targetH / src.getHeight()
                            : (float) targetW / src.getWidth());
            int outW = Math.max(1, Math.round(src.getWidth() * ratio));
            int outH = Math.max(1, Math.round(src.getHeight() * ratio));
            Bitmap cur = src;
            // Reducao em etapas: cada passo no maximo metade, com filtro.
            while (cur.getWidth() > outW * 2 || cur.getHeight() > outH * 2) {
                int nextW = Math.max(outW, cur.getWidth() / 2);
                int nextH = Math.max(outH, cur.getHeight() / 2);
                Bitmap next = Bitmap.createScaledBitmap(cur, nextW, nextH, true);
                if (cur != src) cur.recycle();
                cur = next;
            }
            Bitmap scaled = (cur.getWidth() == outW && cur.getHeight() == outH)
                    ? cur : Bitmap.createScaledBitmap(cur, outW, outH, true);
            if (scaled != cur && cur != src) cur.recycle();
            scaled.setDensity(getResources().getDisplayMetrics().densityDpi);
            BitmapDrawable drawable = new BitmapDrawable(getResources(), scaled);
            drawable.setFilterBitmap(true);
            drawable.setAntiAlias(true);
            drawable.getPaint().setFlags(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            iv.setImageDrawable(drawable);
        } catch (Exception e) {
            iv.setImageResource(resId);
        }
        return iv;
    }

    /** Tamanho visual normal e fixo em dp, igual em celular, tablet
     *  e TV (pedido do Christian apos a v0.28 estourar no tablet).
     *  O que muda por aparelho e so a resolucao em pixels do PNG,
     *  reamostrada em artImage() conforme a densidade da tela. */
    private int artDp(int phoneDp, int maxDp) {
        return Math.min(phoneDp, maxDp);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private TextView pill(String label, boolean primary) {
        int bgc = primary ? chipSelBg : (dark ? Color.rgb(45, 45, 45) : Color.rgb(238, 238, 238));
        int fgc = primary ? chipSelFg : fg;
        TextView b = text(label, 16, fgc, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(rounded(bgc, 30));
        b.setPadding(dp(20), dp(14), dp(20), dp(14));
        b.setFocusable(true); // controle remoto da TV (D-pad)
        b.setOnFocusChangeListener((v, has) -> {
            v.setScaleX(has ? 1.05f : 1f);
            v.setScaleY(has ? 1.05f : 1f);
            v.setAlpha(has ? 1f : 0.92f);
        });
        return b;
    }

    private void styleChip(TextView chip, boolean selected) {
        chip.setBackground(rounded(selected ? chipSelBg
                : (dark ? Color.rgb(45, 45, 45) : Color.rgb(238, 238, 238)), 30));
        chip.setTextColor(selected ? chipSelFg : fg);
    }

    /** Setinha desenhada (icone de verdade, nao caractere de texto):
     *  dois tracos arredondados bem pequenos, no cinza dos textos de
     *  apoio, do tamanho da setinha de notificacao. Gira 180 graus ao
     *  expandir. A linha inteira e tocavel, nao so o icone. */
    private View chevronIcon() {
        final int color = muted;
        final float density = getResources().getDisplayMetrics().density;
        View icon = new View(this) {
            private final android.graphics.Paint paint = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Path path = new android.graphics.Path();
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                super.onDraw(canvas);
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                float halfW = density * 4f;    // icone pequeno: 8dp de largura
                float halfH = density * 2.5f;  // 5dp de altura
                paint.setColor(color);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(density * 1.6f);
                paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
                path.reset();
                path.moveTo(cx - halfW, cy - halfH);
                path.lineTo(cx, cy + halfH);
                path.lineTo(cx + halfW, cy - halfH);
                canvas.drawPath(path, paint);
            }
        };
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    /** Altura verdadeira do texto medido pelo layout interno, incluindo
     *  descida da ultima linha e respiro inferior. Sem isso, no A06 o
     *  TextView com maxLines/ellipsize media ~meia linha a menos e a
     *  segunda linha (recolhido) e a ultima (expandido) saiam cortadas. */
    private void fitCollapsibleHeight(final TextView body) {
        // Espera a passagem de layout terminar: medir antes dela leria o
        // layout antigo (recolhido) e fixaria a altura errada no expandido.
        final android.view.ViewTreeObserver observer = body.getViewTreeObserver();
        if (!observer.isAlive()) { body.post(() -> fitCollapsibleHeight(body)); return; }
        observer.addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                android.view.ViewTreeObserver obs = body.getViewTreeObserver();
                if (obs.isAlive()) obs.removeOnGlobalLayoutListener(this);
                android.text.Layout layout = body.getLayout();
                if (layout == null || body.getWidth() <= 0) return;
                int desired = layout.getHeight()
                        + body.getPaddingTop() + body.getPaddingBottom() + dp(2);
                android.view.ViewGroup.LayoutParams lp = body.getLayoutParams();
                if (lp != null && lp.height != desired) {
                    lp.height = desired;
                    body.setLayoutParams(lp);
                    body.requestLayout();
                }
            }
        });
        body.requestLayout();
    }

    /** O texto inteiro passa de 2 linhas nessa largura? Mede com o
     *  mesmo pincel/fonte do TextView, sem depender do layout atual. */
    private boolean helpNeedsCollapse(TextView body, String full, int availWidthPx) {
        if (availWidthPx <= 0) return true;
        android.text.StaticLayout measured = android.text.StaticLayout.Builder
                .obtain(full, 0, full.length(), body.getPaint(), availWidthPx)
                .setAlignment(android.text.Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.0f)
                .setIncludePad(true)
                .build();
        return measured.getLineCount() > 2;
    }

    /** Texto explicativo recolhido, igual notificacao: se o texto
     *  inteiro nao couber em 2 linhas na largura atual, comeca
     *  recolhido com reticencias e setinha pequena do lado; tocar
     *  expande, tocar de novo recolhe. Se couber inteiro (tela
     *  grande), mostra tudo e nenhuma setinha aparece. A altura e
     *  sempre a do texto medido (fitCollapsibleHeight), nunca a que o
     *  maxLines sozinho devolve, que cortava meia linha no A06. */
    private View collapsibleHelp(final String full, int sp) {
        final LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        row.setPadding(0, dp(2), 0, dp(2));

        final TextView body = text(full, sp, muted, false);
        body.setSingleLine(false);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        body.setIncludeFontPadding(true);
        // Sem multiplicador de espacamento: ele entrava na conta errada
        // de altura no aparelho e ajudava a cortar a ultima linha.
        body.setLineSpacing(0f, 1.0f);
        body.setGravity(Gravity.TOP | Gravity.START);
        body.setPadding(0, 0, 0, dp(4));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(0, -2, 1f);
        bp.setMargins(0, 0, dp(4), 0);
        row.addView(body, bp);

        final View chev = chevronIcon();
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(28), dp(28));
        row.addView(chev, cp);

        final boolean[] expanded = {false};
        final boolean[] needsCollapse = {true};

        // Pre-decide pela largura da tela menos os respiros conhecidos
        // (raiz 24dp + ilha 18dp de cada lado), pra setinha nao piscar
        // nem empurrar o texto no primeiro desenho. O layout real
        // confirma/corrige logo abaixo, inclusive ao girar a tela.
        int estimated = getResources().getDisplayMetrics().widthPixels - dp(84);
        needsCollapse[0] = helpNeedsCollapse(body, full, estimated);
        chev.setVisibility(needsCollapse[0] ? View.VISIBLE : View.GONE);
        row.setFocusable(needsCollapse[0]);
        row.setClickable(needsCollapse[0]);
        row.setContentDescription(needsCollapse[0] ? "Mostrar texto todo" : null);

        // Largura mudou (girar, tema, fonte, tela grande): remede se o
        // texto ainda precisa recolher. A largura de referencia e a
        // do texto sem a setinha, pra decisao nao oscilar: se cabe
        // inteiro sem setinha, ela some e o texto fica todo visivel.
        final int[] lastWidth = {0};
        body.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            int w = r - l;
            if (w <= 0 || w == lastWidth[0]) return;
            lastWidth[0] = w;
            int fullWidth = w + (chev.getVisibility() == View.VISIBLE ? dp(32) : 0);
            boolean needs = helpNeedsCollapse(body, full, fullWidth);
            if (needs != needsCollapse[0]) {
                needsCollapse[0] = needs;
                if (!needs && expanded[0]) {
                    expanded[0] = false;
                    chev.setRotation(0f);
                    body.setMaxLines(2);
                    body.setEllipsize(TextUtils.TruncateAt.END);
                }
                chev.setVisibility(needs ? View.VISIBLE : View.GONE);
                row.setFocusable(needs);
                row.setClickable(needs);
                row.setContentDescription(needs
                        ? (expanded[0] ? "Recolher texto" : "Mostrar texto todo") : null);
                android.view.ViewGroup.LayoutParams lp = body.getLayoutParams();
                if (lp != null) lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                row.requestLayout();
            }
            fitCollapsibleHeight(body);
        });
        fitCollapsibleHeight(body);

        row.setOnClickListener(v -> {
            if (!needsCollapse[0]) return;
            expanded[0] = !expanded[0];
            if (expanded[0]) {
                body.setEllipsize(null);
                body.setMaxLines(Integer.MAX_VALUE);
                row.setContentDescription("Recolher texto");
            } else {
                body.setMaxLines(2);
                body.setEllipsize(TextUtils.TruncateAt.END);
                row.setContentDescription("Mostrar texto todo");
            }
            chev.animate().rotation(expanded[0] ? 180f : 0f).setDuration(180).start();
            // Volta pra altura livre, remede o texto novo e fixa a altura
            // verdadeira: nada de ultima linha cortada ou sobreposta.
            android.view.ViewGroup.LayoutParams lp = body.getLayoutParams();
            if (lp != null) lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
            body.requestLayout();
            row.requestLayout();
            fitCollapsibleHeight(body);
        });
        return row;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int mt, int mb) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(0, dp(mt), 0, dp(mb));
        return p;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(24), dp(28), dp(24), dp(28));
        scroll.addView(root);

        int homeMascotDp = artDp(150, 205);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                homeMascotDp, homeMascotDp);
        root.addView(mascot, new LinearLayout.LayoutParams(dp(homeMascotDp), dp(homeMascotDp)));

        int homeNomeDp = artDp(120, 164);
        ImageView nome = artImage(dark ? R.drawable.nome_escuro : R.drawable.nome_claro,
                homeNomeDp, 0);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(homeNomeDp), -2);
        np.setMargins(0, dp(2), 0, dp(4));
        root.addView(nome, np);

        statusView = text("Dois aparelhos, um elo. Pelo cabo, sem atraso de Wi-Fi.", 15, muted, false);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(8), dp(2), dp(8), dp(18));
        root.addView(statusView);

        // Modo: Transmitir / Receber (pilulas, selecionado invertido, estilo Frogg)
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeTx = pill("Transmitir", true);
        modeRx = pill("Receber", false);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, -2, 1f);
        half.setMargins(dp(4), 0, dp(4), 0);
        modeRow.addView(modeTx, half);
        modeRow.addView(modeRx, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(modeRow, lp(-1, -2, 0, 16));
        modeTx.setOnClickListener(v -> setMode(true));
        modeRx.setOnClickListener(v -> setMode(false));

        // Caixa Transmitir
        txBox = new LinearLayout(this);
        txBox.setOrientation(LinearLayout.VERTICAL);
        txBox.setBackground(rounded(cardBg, 24));
        txBox.setPadding(dp(18), dp(16), dp(18), dp(16));
        TextView txTitle = text("Neste aparelho (celular)", 16, fg, true);
        txBox.addView(txTitle);
        View txHelp = collapsibleHelp("1. Liga o cabo USB no tablet (sem tethering, só o cabo).\n"
                + "2. No tablet, abre o Nexo em Receber e deixa esperando.\n"
                + "3. Toca em Transmitir aqui, aceita capturar a tela e as permissões USB "
                + "nos dois aparelhos (o celular é o chefe do cabo).\n"
                + "Os dados vão direto pelo cabo (AOA), sem rede. Wi-Fi só entra se o cabo "
                + "falhar, e a tela avisa qual transporte está usando. Por padrão o som fica "
                + "no celular (fone nele é o menor atraso); som e toque do receptor são "
                + "opcionais abaixo, desligados até você ligar.", 14);
        txHelp.setPadding(0, dp(8), 0, dp(12));
        txBox.addView(txHelp);

        ipField = new EditText(this);
        ipField.setHint("IP do tablet só pra Wi-Fi manual (vazio = cabo)");
        ipField.setTextColor(fg);
        ipField.setHintTextColor(muted);
        ipField.setTextSize(15);
        ipField.setSingleLine(true);
        ipField.setBackground(rounded(dark ? Color.rgb(45, 45, 45) : Color.WHITE, 18));
        ipField.setPadding(dp(16), dp(12), dp(16), dp(12));
        txBox.addView(ipField, lp(-1, -2, 0, 12));

        TextView qTitle = text("Qualidade x calor/lag", 15, fg, true);
        qTitle.setPadding(0, 0, 0, dp(8)); txBox.addView(qTitle);
        LinearLayout resRow = new LinearLayout(this);
        res540 = pill("Fresco", false); res720 = pill("Equilibrado", false); resNitido = pill("Nítido", false);
        for (TextView c : new TextView[]{res540, res720, resNitido}) {
            c.setTextSize(13); c.setPadding(dp(6), dp(12), dp(6), dp(12));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            cp.setMargins(dp(3), 0, dp(3), 0); resRow.addView(c, cp);
        }
        txBox.addView(resRow, lp(-1, -2, 0, 6));
        View qHelp = collapsibleHelp("Fresco: 960p, 2,8 Mbps, menos calor. Equilibrado: 1152p, 4 Mbps. "
                + "Nítido: 1280p, 5 Mbps, como a v0.6. Se esquentar, o bitrate baixa sozinho "
                + "antes de travar. A escolha fica salva.", 13);
        qHelp.setPadding(0, 0, 0, dp(10)); txBox.addView(qHelp);
        res540.setOnClickListener(v -> setQuality(0));
        res720.setOnClickListener(v -> setQuality(1));
        resNitido.setOnClickListener(v -> setQuality(2));
        refreshQualityChips();

        TextView fpsTitle = text("Quadros por segundo", 15, fg, true);
        fpsTitle.setPadding(0, 0, 0, dp(8)); txBox.addView(fpsTitle);
        LinearLayout fpsRow = new LinearLayout(this);
        fps24 = pill("24 fps", false); fps30 = pill("30 fps", false); fps60 = pill("60 fps", false);
        for (TextView c : new TextView[]{fps24, fps30, fps60}) {
            c.setTextSize(13); c.setPadding(dp(6), dp(12), dp(6), dp(12));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            cp.setMargins(dp(3), 0, dp(3), 0); fpsRow.addView(c, cp);
        }
        txBox.addView(fpsRow, lp(-1, -2, 0, 6));
        View fpsHelp = collapsibleHelp("60 fps é mais fluido, mas esquenta mais e só aparece se o "
                + "jogo e o celular entregarem; os números no tablet mostram o fps real, "
                + "não o alvo. 24 fps economiza calor. A escolha fica salva.", 13);
        fpsHelp.setPadding(0, 0, 0, dp(10)); txBox.addView(fpsHelp);
        fps24.setOnClickListener(v -> setFps(24));
        fps30.setOnClickListener(v -> setFps(30));
        fps60.setOnClickListener(v -> setFps(60));
        refreshFpsChips();

        blackChip = pill("Tela do celular preta: ligada", true);
        blackChip.setTextSize(14);
        txBox.addView(blackChip, lp(-1, -2, 0, 0));
        blackChip.setOnClickListener(v -> {
            blackScreen = !blackScreen;
            blackChip.setText("Tela do celular preta: " + (blackScreen ? "ligada" : "desligada"));
            styleChip(blackChip, blackScreen);
        });
        audioChip = pill("", false); audioChip.setTextSize(14);
        txBox.addView(audioChip, lp(-1, -2, 10, 0));
        audioChip.setOnClickListener(v -> {
            audioToRx = !audioToRx;
            getSharedPreferences("nexo", MODE_PRIVATE).edit()
                    .putBoolean("audioToRx", audioToRx).apply();
            refreshOptionalChips();
            Net.diag("som no receptor: " + (audioToRx ? "ligado" : "desligado"));
        });
        touchChip = pill("", false); touchChip.setTextSize(14);
        txBox.addView(touchChip, lp(-1, -2, 10, 0));
        touchChip.setOnClickListener(v -> {
            touchToTx = !touchToTx;
            getSharedPreferences("nexo", MODE_PRIVATE).edit()
                    .putBoolean("touchToTx", touchToTx).apply();
            refreshOptionalChips();
            Net.diag("toque do receptor: " + (touchToTx ? "ligado" : "desligado"));
            if (touchToTx && TouchService.instance == null) {
                Toast.makeText(this, "Pra o toque funcionar, ativa o serviço "
                        + "“Nexo: toque do receptor” em Acessibilidade. "
                        + "Sem isso nada é tocado no celular.", Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception ignored) {}
            }
        });
        wifiTvChip = pill("", false); wifiTvChip.setTextSize(14);
        txBox.addView(wifiTvChip, lp(-1, -2, 10, 0));
        wifiTvChip.setOnClickListener(v -> {
            wifiOnlyTv = !wifiOnlyTv;
            getSharedPreferences("nexo", MODE_PRIVATE).edit()
                    .putBoolean("wifiOnlyTv", wifiOnlyTv).apply();
            refreshOptionalChips();
            Net.diag("modo TV Wi-Fi: " + (wifiOnlyTv ? "ligado" : "desligado"));
        });
        View optHelp = collapsibleHelp("Som no receptor: manda o áudio do jogo pro tablet/TV "
                + "(pede permissão de microfone; alguns jogos bloqueiam a captura do som). "
                + "Toque do receptor: tocar na tela grande toca aqui (pede ativar o serviço "
                + "de acessibilidade do Nexo; no receptor, liga “Enviar toque” também). "
                + "Modo TV: ignora o cabo e procura o receptor no Wi-Fi, pra TV Android "
                + "com o Nexo em Receber na mesma rede. Tudo desligado por padrão.", 13);
        optHelp.setPadding(0, dp(10), 0, 0);
        txBox.addView(optHelp);
        refreshOptionalChips();
        root.addView(txBox, lp(-1, -2, 0, 16));

        // Caixa Receber
        rxBox = new LinearLayout(this);
        rxBox.setOrientation(LinearLayout.VERTICAL);
        rxBox.setBackground(rounded(cardBg, 24));
        rxBox.setPadding(dp(18), dp(16), dp(18), dp(16));
        rxBox.addView(text("Neste aparelho (tablet)", 16, fg, true));
        View rxHelp = collapsibleHelp("Liga o cabo no celular e toca em Receber aqui. Depois toca em "
                + "Transmitir no celular: ele coloca este tablet em modo acessório pelo cabo. "
                + "Aceita a permissão USB se aparecer. A imagem abre em tela cheia e os "
                + "números mostram o transporte (cabo ou Wi-Fi). Toca na tela pra esconder todo o HUD, toca de novo pra mostrar. "
                + "Numa TV Android: instala este mesmo Nexo, abre em Receber na mesma rede Wi-Fi "
                + "e no celular liga “Modo TV” em Transmitir (TV não vira acessório USB, então é Wi-Fi).", 14);
        rxHelp.setPadding(0, dp(8), 0, 0);
        rxBox.addView(rxHelp);
        TextView aspectTitle = text("Proporção da imagem", 15, fg, true);
        aspectTitle.setPadding(0, dp(14), 0, dp(8));
        rxBox.addView(aspectTitle);
        LinearLayout aspectRow = new LinearLayout(this);
        aspectRow.setOrientation(LinearLayout.HORIZONTAL);
        aspectStretch = pill("Esticar", false);
        aspectOriginal = pill("Original", false);
        aspectCrop = pill("Cortar 16:9", false);
        for (TextView chip : new TextView[]{aspectStretch, aspectOriginal, aspectCrop}) {
            chip.setTextSize(13);
            chip.setPadding(dp(6), dp(12), dp(6), dp(12));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            cp.setMargins(dp(3), 0, dp(3), 0);
            aspectRow.addView(chip, cp);
        }
        rxBox.addView(aspectRow);
        View aspectHelp = collapsibleHelp("Esticar preenche distorcendo. Original mantém a proporção "
                + "do celular com faixas pretas. Cortar 16:9 preenche cortando as bordas, "
                + "sem distorcer. A escolha fica salva.", 13);
        aspectHelp.setPadding(0, dp(8), 0, 0);
        rxBox.addView(aspectHelp);
        aspectStretch.setOnClickListener(v -> setAspectMode(0));
        aspectOriginal.setOnClickListener(v -> setAspectMode(1));
        aspectCrop.setOnClickListener(v -> setAspectMode(2));
        refreshAspectChips();
        touchSendChip = pill("", false); touchSendChip.setTextSize(14);
        rxBox.addView(touchSendChip, lp(-1, -2, 14, 0));
        touchSendChip.setOnClickListener(v -> {
            touchSend = !touchSend;
            getSharedPreferences("nexo", MODE_PRIVATE).edit()
                    .putBoolean("touchSend", touchSend).apply();
            refreshOptionalChips();
            Net.diag("enviar toque do receptor: " + (touchSend ? "ligado" : "desligado"));
        });
        View touchHelp = collapsibleHelp("Enviar toque: tocar/arrastar nesta tela toca no celular "
                + "(precisa do “Toque do receptor” ligado no celular e do serviço de "
                + "acessibilidade ativo lá). Com isso ligado, dois dedos mostram/escondem o HUD. "
                + "Desligado por padrão.", 13);
        touchHelp.setPadding(0, dp(8), 0, 0);
        rxBox.addView(touchHelp);
        refreshOptionalChips();
        rxBox.setVisibility(View.GONE);
        root.addView(rxBox, lp(-1, -2, 0, 16));

        startBtn = pill("Transmitir", true);
        startBtn.setTextSize(19);
        root.addView(startBtn, lp(-1, -2, 0, 12));
        startBtn.setOnClickListener(v -> onStartPressed());

        statsView = text("", 14, muted, false);
        statsView.setGravity(Gravity.CENTER);
        root.addView(statsView);

        // Tema igual ao Frogg: Sistema / Claro / Escuro, escolha salva.
        // Ilha cinza igual ao painel principal (Transmitir/Receber).
        LinearLayout themeBox = new LinearLayout(this);
        themeBox.setOrientation(LinearLayout.VERTICAL);
        themeBox.setBackground(rounded(cardBg, 24));
        themeBox.setPadding(dp(18), dp(16), dp(18), dp(16));
        TextView themeTitle = text("Tema", 16, fg, true);
        themeTitle.setPadding(0, 0, 0, dp(10));
        themeBox.addView(themeTitle);
        LinearLayout themeRow = new LinearLayout(this);
        themeRow.setOrientation(LinearLayout.HORIZONTAL);
        themeSystem = pill("Sistema", false);
        themeLight = pill("Claro", false);
        themeDark = pill("Escuro", false);
        for (TextView c : new TextView[]{themeSystem, themeLight, themeDark}) {
            c.setTextSize(14); c.setPadding(dp(6), dp(14), dp(6), dp(14));
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            cp.setMargins(dp(3), 0, dp(3), 0); themeRow.addView(c, cp);
        }
        themeBox.addView(themeRow);
        View themeHelp = collapsibleHelp("Sistema segue o modo do celular. Claro e Escuro forçam o visual "
                + "do Nexo.", 13);
        themeHelp.setPadding(0, dp(10), 0, 0);
        themeBox.addView(themeHelp);
        root.addView(themeBox, lp(-1, -2, 6, 0));
        themeSystem.setOnClickListener(v -> setThemeMode(0));
        themeLight.setOnClickListener(v -> setThemeMode(1));
        themeDark.setOnClickListener(v -> setThemeMode(2));
        refreshThemeChips();

        // Assinatura e, embaixo dela, Buscar atualizações (igual ao Frogg).
        TextView credit = text("Nexo v" + APP_VERSION + " · By @thianmatos", 13, muted, false);
        credit.setGravity(Gravity.CENTER);
        root.addView(credit, lp(-1, -2, 22, 0));

        updateBtn = pill("Buscar atualizações", false);
        updateBtn.setTextSize(16);
        root.addView(updateBtn, lp(-1, -2, 14, 0));
        updateBtn.setOnClickListener(v -> onUpdateButtonPressed());
        refreshUpdateButton();
        return scroll;
    }


    private void refreshThemeChips() {
        if (themeSystem == null) return;
        styleChip(themeSystem, themeMode == 0);
        styleChip(themeLight, themeMode == 1);
        styleChip(themeDark, themeMode == 2);
    }

    private void setThemeMode(int mode) {
        if (mode == themeMode) { refreshThemeChips(); return; }
        themeMode = mode;
        getSharedPreferences("nexo", MODE_PRIVATE).edit().putInt("tema", mode).apply();
        Net.diag("ajuste: tema = " + mode + " (0 sistema, 1 claro, 2 escuro)");
        rebuildHome();
    }

    /** Reconstrói só a tela inicial com o tema novo, mantendo modo,
     *  IP digitado e o que estiver por cima (recebendo, janelas). */
    private void rebuildHome() {
        if (rootFrame == null || homeView == null) return;
        String ip = ipField != null ? ipField.getText().toString() : "";
        boolean tx = transmitMode;
        applyTheme();
        View fresh = buildUi();
        int idx = rootFrame.indexOfChild(homeView);
        if (idx < 0) idx = 0;
        rootFrame.removeView(homeView);
        homeView = fresh;
        rootFrame.addView(homeView, idx);
        if (ipField != null) ipField.setText(ip);
        setMode(tx);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (themeMode == 0) rebuildHome();
    }

    /** Janela unica da primeira abertura: explica o que o Nexo faz e
     *  tudo que ele pede, antes de qualquer permissao ser solicitada.
     *  Botao Entendi fixo embaixo; nao volta nas proximas aberturas. */
    private void showWelcome() {
        if (isFinishing() || receiving) return;
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(dark ? Color.argb(235, 0, 0, 0)
                : Color.argb(235, 255, 255, 255));
        overlay.setClickable(true);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(cardBg, 28));
        card.setPadding(dp(22), dp(20), dp(22), dp(20));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -1);
        cp.setMargins(dp(18), dp(24), dp(18), dp(24));
        overlay.addView(card, cp);

        int dialogMascotDp = artDp(92, 126);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                dialogMascotDp, dialogMascotDp);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(dialogMascotDp), dp(dialogMascotDp));
        mp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(mascot, mp);
        TextView title = text("Antes de começar", 24, fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(4));
        card.addView(title);
        TextView sub = text("O que o Nexo faz e tudo que ele pode pedir", 14, muted, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, dp(12));
        card.addView(sub);

        ScrollView scroll = new ScrollView(this);
        TextView body = text(
                "O Nexo transforma um tablet, celular antigo ou TV Android na tela grande "
                + "do seu celular. Um aparelho transmite, o outro recebe. Pelo cabo USB "
                + "o atraso é bem menor que pelo Wi-Fi; na TV, a conexão é por Wi-Fi.\n\n"
                + "O QUE ELE PEDE E PRA QUÊ\n\n"
                + "• Capturar a tela: só quando você toca em Transmitir e aceita. É a imagem "
                + "que vai pro outro aparelho. Parou a transmissão, a captura para junto.\n\n"
                + "• USB: pra conversar com o outro aparelho pelo cabo. O celular comanda o "
                + "cabo e o tablet vira acessório; os dois podem pedir essa permissão.\n\n"
                + "• Aparecer sobre outros apps: pra deixar a tela do celular preta durante "
                + "o jogo e mostrar o botão “Parar transmissão” no meio dela. O botão não "
                + "aparece na tela grande.\n\n"
                + "• Notificações e serviço em primeiro plano: pra transmissão continuar com "
                + "o jogo aberto, mostrar o aviso de bateria baixa e permitir parar pela "
                + "notificação.\n\n"
                + "• Internet e Wi-Fi local: pra encontrar o receptor no modo TV/reserva, "
                + "receber pelo Wi-Fi e, só quando você tocar em “Buscar atualizações” e confirmar, baixar a atualização dentro do próprio app e pedir permissão para instalá-la, consultando a página oficial do Nexo no GitHub. Pelo cabo, a imagem não "
                + "passa pela internet.\n\n"
                + "• Manter o aparelho acordado: pra tela grande não apagar no meio da sessão.\n\n"
                + "OPCIONAIS, DESLIGADOS ATÉ VOCÊ LIGAR\n\n"
                + "• Som no receptor: pede permissão de microfone porque é assim que o "
                + "Android libera capturar o áudio do jogo. Nada do ambiente é gravado. "
                + "Alguns jogos podem bloquear o próprio som.\n\n"
                + "• Toque do receptor: pede ativar o serviço de acessibilidade do Nexo no "
                + "celular, pra tocar na tela grande e esse toque acontecer no celular. "
                + "Sem ligar os interruptores e ativar o serviço, nada é tocado.\n\n"
                + "O Nexo não pede conta e não manda sua tela pra servidor nenhum: a imagem "
                + "vai direto de um aparelho pro outro. Jogar e transmitir consome bateria "
                + "e esquenta o celular, por isso ele avisa a bateria e alivia a qualidade "
                + "sozinho quando esquenta.\n\n"
                + "Baixe o Nexo só da página oficial do @thianmatos. Se algum pedido não "
                + "fizer sentido pra você, não aceite: sem a permissão, só aquela função "
                + "não funciona.", 15, fg, false);
        body.setLineSpacing(dp(3), 1f);
        scroll.addView(body);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        TextView ok = pill("Entendi", true);
        ok.setTextSize(17);
        card.addView(ok, lp(-1, -2, 16, 0));
        ok.setOnClickListener(v -> {
            getSharedPreferences("nexo", MODE_PRIVATE).edit()
                    .putBoolean("welcomeSeen", true).apply();
            rootFrame.removeView(overlay);
            Net.diag("janela inicial: Entendi");
        });
        rootFrame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        ok.requestFocus();
    }

    private int compareVersions(String a, String b) {
        String[] pa = a.replaceAll("[^0-9.]", "").split("\\.");
        String[] pb = b.replaceAll("[^0-9.]", "").split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int x = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
            int y = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private void setUpdateButton(String label, boolean enabled) {
        if (updateBtn == null) return;
        updateBtn.setText(label);
        updateBtn.setEnabled(enabled);
        updateBtn.setClickable(enabled);
        updateBtn.setAlpha(enabled ? 1f : 0.55f);
    }

    private void updateButtonResult(String label) {
        setUpdateButton(label, true);
        handler.postDelayed(() -> {
            if (!checkingUpdate) refreshUpdateButton();
        }, 7000);
    }


    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("nexo", MODE_PRIVATE);
    }
    private long currentVersionCode() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return 19; }
    }
    private java.util.Set<String> signatureDigests(PackageInfo pi) {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
                // Assinante unico: getApkContentsSigners() pode voltar
                // vazio/null (a doc manda usar o historico nesse caso;
                // mesmo tratamento do AssinaturaOficial do NV-CAT).
                // Sem isso a v0.17 acusava "assinatura diferente" num
                // APK legitimo com a mesma chave (falso positivo).
                sigs = pi.signingInfo.hasMultipleSigners()
                        ? pi.signingInfo.getApkContentsSigners()
                        : pi.signingInfo.getSigningCertificateHistory();
                if (sigs == null || sigs.length == 0)
                    sigs = pi.signingInfo.getApkContentsSigners();
                if (sigs == null || sigs.length == 0)
                    sigs = pi.signingInfo.getSigningCertificateHistory();
            }
            if (sigs == null || sigs.length == 0) sigs = pi.signatures;
            if (sigs != null) for (Signature sig : sigs) {
                byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(sig.toByteArray());
                StringBuilder h = new StringBuilder();
                for (byte b : d) h.append(String.format(Locale.US, "%02x", b));
                out.add(h.toString());
            }
        } catch (Exception ignored) {}
        return out;
    }
    /** Anti-loop NV-CAT: so aceita APK do mesmo pacote, assinado com
     *  a mesma chave, versionCode MAIOR que o instalado e versao
     *  maior que a atual. Mesmo/velho nunca e oferecido de novo. */
    private String validateUpdateApk(File f) {
        try {
            if (f == null || !f.exists() || f.length() == 0) return "arquivo vazio";
            // Os dois flags juntos: em algumas versoes do Android,
            // getPackageArchiveInfo so popula signingInfo se
            // GET_SIGNATURES tambem for passado.
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                            | PackageManager.GET_SIGNATURES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo cand = getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), flags);
            if (cand == null) return "APK inválido";
            if (!getPackageName().equals(cand.packageName)) return "pacote diferente";
            long candCode = Build.VERSION.SDK_INT >= 28 ? cand.getLongVersionCode() : cand.versionCode;
            if (candCode <= currentVersionCode()) return "versão igual ou anterior";
            if (cand.versionName == null || compareVersions(cand.versionName, APP_VERSION) <= 0)
                return "versão igual ou anterior";
            PackageInfo cur = getPackageManager().getPackageInfo(getPackageName(), flags);
            java.util.Set<String> a = signatureDigests(cur), b = signatureDigests(cand);
            Net.diag("atualizacao: assinaturas instalada=" + a.size()
                    + " candidata=" + b.size()
                    + " iguais=" + a.equals(b));
            if (a.isEmpty() || b.isEmpty() || !a.equals(b)) return "assinatura diferente";
            return null;
        } catch (Exception e) { return "não deu pra conferir o APK"; }
    }
    /** Na abertura: apaga .part e qualquer arquivo de atualizacao que
     *  nao seja o pendente valido, e abandona sessoes velhas do
     *  PackageInstaller. Nada de atualizacao pode acumular no aparelho. */
    private void cleanupUpdateCache() {
        new Thread(() -> {
            try {
                UpdateInstaller.abandonOwnSessions(this);
                File dir = new File(getCacheDir(), "updates");
                File[] files = dir.listFiles();
                if (files == null) return;
                String pending = prefs().getString("update_pending_name", "");
                for (File f : files) {
                    if (!f.isFile()) continue;
                    if (f.getName().endsWith(".part") || !f.getName().equals(pending)) {
                        if (f.delete()) Net.diag("atualizacao: limpeza apagou " + f.getName());
                    }
                }
            } catch (Exception ignored) {}
        }, "nexo-update-cleanup").start();
    }
    private void clearPendingUpdate(boolean deleteFile) {
        String name = prefs().getString("update_pending_name", "");
        if (deleteFile && !name.isEmpty()) {
            try { new File(new File(getCacheDir(), "updates"), name).delete(); } catch (Exception ignored) {}
        }
        prefs().edit().remove("update_pending_version").remove("update_pending_name")
                .remove("update_pending_url").apply();
        pendingUpdateFile = null;
    }
    private File pendingDownloadedApk() {
        String name = prefs().getString("update_pending_name", "");
        if (name.isEmpty() || name.contains("/") || name.contains("..")) return null;
        File f = new File(new File(getCacheDir(), "updates"), name);
        String err = validateUpdateApk(f);
        if (err != null) {
            Net.diag("atualizacao: pendente descartado (" + err + ")");
            clearPendingUpdate(true);
            return null;
        }
        pendingUpdateFile = f;
        return f;
    }
    private void refreshUpdateButton() {
        if (updateBtn == null || checkingUpdate || downloadingUpdate) return;
        setUpdateButton(pendingDownloadedApk() != null
                ? "Instalar atualização" : "Buscar atualizações", true);
    }
    private void onUpdateButtonPressed() {
        if (checkingUpdate || downloadingUpdate) return;
        if (pendingDownloadedApk() != null) {
            if (canInstallPackages()) launchUpdateInstaller();
            else requestInstallPermission();
            return;
        }
        checkForUpdate();
    }
    private boolean canInstallPackages() {
        if (Build.VERSION.SDK_INT < 26) return true;
        try { return getPackageManager().canRequestPackageInstalls(); }
        catch (Exception e) { return false; }
    }
    private void requestInstallPermission() {
        awaitingInstallPermission = true;
        try {
            Toast.makeText(this, "Permita instalar apps pelo Nexo para concluir a atualização dentro do app.", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            awaitingInstallPermission = false;
            Toast.makeText(this, "Não deu pra abrir a permissão de instalação. A atualização continua baixada no botão abaixo.", Toast.LENGTH_LONG).show();
        }
    }
    private void launchUpdateInstaller() {
        java.io.File f = pendingDownloadedApk();
        if (f == null) { refreshUpdateButton(); return; }
        refreshUpdateButton();
        UpdateInstaller.install(this, f);
    }
    /** Download DENTRO do app, com progresso, sem sair pra site. */
    private void startUpdateDownload(String ver, long expectedSize, String url, String assetName) {
        if (downloadingUpdate) return;
        if (url == null || !url.startsWith("https://")) {
            UpdateNotify.markDownloadStarting(this, ver);
            UpdateNotify.notifyFailure(this, false);
            Toast.makeText(this, "A atualização foi encontrada, mas sem download oficial seguro.", Toast.LENGTH_LONG).show();
            return;
        }
        // Teto duro: nunca baixar mais que o tamanho oficial, nem
        // mais que 5 MB em hipotese nenhuma.
        final long cap = expectedSize > 0
                ? Math.min(expectedSize, MAX_UPDATE_BYTES) : MAX_UPDATE_BYTES;
        if (expectedSize > MAX_UPDATE_BYTES) {
            UpdateNotify.markDownloadStarting(this, ver);
            UpdateNotify.notifyFailure(this, false);
            Toast.makeText(this, "A atualização anunciada é maior que o tamanho esperado do Nexo e foi recusada por segurança.", Toast.LENGTH_LONG).show();
            return;
        }
        downloadingUpdate = true;
        UpdateNotify.markDownloadStarting(this, ver);
        setUpdateButton("Baixando atualização…", false);
        final String name = "Nexo.v" + ver + ".apk";
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(dark ? Color.argb(220,0,0,0) : Color.argb(220,255,255,255));
        overlay.setClickable(true);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(cardBg, 28));
        card.setPadding(dp(22), dp(20), dp(22), dp(20));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1,-2);
        cp.gravity = Gravity.CENTER; cp.setMargins(dp(22),dp(24),dp(22),dp(24));
        overlay.addView(card, cp);
        int dialogMascotDp = artDp(92, 126);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                dialogMascotDp, dialogMascotDp);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(dialogMascotDp),dp(dialogMascotDp));
        mp.gravity = Gravity.CENTER_HORIZONTAL; card.addView(mascot, mp);
        TextView title = text("Baixando atualização…", 22, fg, true);
        title.setGravity(Gravity.CENTER); title.setPadding(0,dp(10),0,dp(6)); card.addView(title);
        final TextView pct = text("0%", 30, fg, true); pct.setGravity(Gravity.CENTER); card.addView(pct);
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100); card.addView(bar, lp(-1,-2,14,0));
        TextView note = text("Baixando dentro do Nexo, sem sair pra site nenhum. Depois o Android confirma a instalação por cima, sem desinstalar.", 14, muted, false);
        note.setGravity(Gravity.CENTER); note.setPadding(dp(6),dp(14),dp(6),0); card.addView(note);
        rootFrame.addView(overlay, new FrameLayout.LayoutParams(-1,-1));
        new Thread(() -> {
            File tmp = null;
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("sem espaço de cache");
                tmp = new File(dir, name + ".part");
                File out = new File(dir, name);
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000); c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Nexo/" + APP_VERSION + " (Android)");
                if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
                long total = c.getContentLengthLong();
                if (total > cap) throw new Exception("download maior que o oficial");
                if (total <= 0) total = expectedSize;
                long done = 0; int last = -1;
                try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) {
                        // Aborta DURANTE o download se passar do teto:
                        // o .part e apagado no catch, nada acumula.
                        if (done + n > cap)
                            throw new Exception("download maior que o oficial (interrompido por segurança)");
                        fos.write(buf,0,n); done += n;
                        final int pc = total > 0 ? (int)Math.min(100, done*100/total) : -1;
                        final long d = done;
                        if (pc != last) { last = pc; handler.post(() -> {
                            if (pc >= 0) { pct.setText(pc + "%"); bar.setProgress(pc); }
                            else pct.setText(formatSize(d));
                        }); }
                    }
                }
                if (total > 0 && done != total) throw new Exception("download incompleto");
                if (expectedSize > 0 && done != expectedSize) throw new Exception("tamanho diferente do oficial");
                String err = validateUpdateApk(tmp);
                if (err != null) throw new Exception(err);
                if (out.exists() && !out.delete()) throw new Exception("não deu pra substituir o arquivo");
                if (!tmp.renameTo(out)) throw new Exception("não deu pra guardar o APK");
                tmp = null;
                prefs().edit().putString("update_pending_version", ver)
                        .putString("update_pending_name", name)
                        .putString("update_pending_url", url)
                        .remove("update_dismissed_version").apply();
                pendingUpdateFile = out;
                Net.diag("atualizacao: v" + ver + " baixada e conferida dentro do app");
                handler.post(() -> {
                    downloadingUpdate = false;
                    rootFrame.removeView(overlay);
                    refreshUpdateButton();
                    if (canInstallPackages()) launchUpdateInstaller();
                    else requestInstallPermission();
                });
            } catch (Exception e) {
                if (tmp != null) try { tmp.delete(); } catch (Exception ignored) {}
                // Download ou conferencia (assinatura/versao/tamanho)
                // falhou: avisa uma vez, sem tocar no pendente antigo.
                UpdateNotify.notifyFailure(this, false);
                Net.diag("atualizacao: download falhou " + e);
                handler.post(() -> {
                    downloadingUpdate = false;
                    rootFrame.removeView(overlay);
                    refreshUpdateButton();
                    Toast.makeText(this, "Não deu pra baixar a atualização (" + e.getMessage() + "). Confira a internet e tente de novo pelo botão abaixo.", Toast.LENGTH_LONG).show();
                });
            }
        }, "nexo-update-download").start();
    }

    /** Busca manual, igual ao Frogg: botao mostra que esta procurando,
     *  avisa se ja e a mais recente e abre a janela da atualizacao com
     *  o que ela traz. Repositorio futuro: thianmatos/Nexo. Enquanto
     *  nao houver release publicada, diz isso sem fingir sucesso. */
    private void checkForUpdate() {
        if (checkingUpdate) return;
        checkingUpdate = true;
        setUpdateButton("Buscando atualização…", false);
        Net.diag("atualizacao: busca manual iniciada");
        new Thread(() -> {
            int code = -1;
            String ver = "", body = "", url = "", name = "";
            long size = 0;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_API).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "Nexo/" + APP_VERSION + " (Android)");
                code = c.getResponseCode();
                if (code == 200) {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                    r.close();
                    org.json.JSONObject j = new org.json.JSONObject(sb.toString());
                    ver = j.optString("tag_name", "").replaceFirst("(?i)^v", "");
                    body = j.optString("body", "");
                    org.json.JSONArray assets = j.optJSONArray("assets");
                    if (assets != null) for (int i = 0; i < assets.length(); i++) {
                        org.json.JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String n = a.optString("name", "");
                        if (!n.toLowerCase(Locale.US).endsWith(".apk")) continue;
                        name = n;
                        url = a.optString("browser_download_url", "");
                        size = a.optLong("size", 0);
                        java.util.regex.Matcher m = java.util.regex.Pattern
                                .compile("(?i)v?(\\d+\\.\\d+(?:\\.\\d+)?)")
                                .matcher(n);
                        if (m.find()) ver = m.group(1);
                        break;
                    }
                    if (url.isEmpty()) url = j.optString("html_url", "");
                }
            } catch (Exception e) {
                Net.diag("atualizacao: busca falhou " + e);
            }
            final int fCode = code;
            final String fVer = ver, fBody = body, fUrl = url, fName = name;
            final long fSize = size;
            handler.post(() -> {
                checkingUpdate = false;
                if (fCode == 404) {
                    Net.diag("atualizacao: nenhuma release publicada ainda");
                    updateButtonResult("Atualizações ainda não publicadas");
                    Toast.makeText(this, "O Nexo ainda não tem atualização publicada "
                            + "na página oficial. Você está na v" + APP_VERSION + ".",
                            Toast.LENGTH_LONG).show();
                } else if (fCode != 200 || fVer.isEmpty()) {
                    updateButtonResult("Não deu pra buscar. Toque pra tentar de novo");
                    Toast.makeText(this, "Não deu pra buscar agora. Confira a internet "
                            + "e tente de novo.", Toast.LENGTH_LONG).show();
                } else if (compareVersions(fVer, APP_VERSION) > 0) {
                    // Lembrada como "depois": nao vira loop de aviso;
                    // busca manual (toque da pessoa) mostra de novo.
                    Net.diag("atualizacao: v" + fVer + " disponivel"
                            + (fVer.equals(prefs().getString("update_dismissed_version","")) ? " (adiada antes)" : ""));
                    updateButtonResult("Atualização v" + fVer + " disponível");
                    showUpdateDialog(fVer, fSize, fBody, fUrl, fName);
                } else {
                    // Igual/velha: limpa pendente e adiada, nunca reoferece.
                    clearPendingUpdate(true);
                    prefs().edit().remove("update_dismissed_version").apply();
                    Net.diag("atualizacao: ja esta na versao mais recente");
                    updateButtonResult("Você já está na versão mais recente");
                    Toast.makeText(this, "Você já está na versão mais recente (v"
                            + APP_VERSION + ").", Toast.LENGTH_LONG).show();
                }
            });
        }, "nexo-update-check").start();
    }

    private String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024) return Math.max(1, Math.round(bytes / 1024f)) + " KB";
        float mb = bytes / (1024f * 1024f);
        return mb < 10 ? String.format(Locale.US, "%.1f MB", mb)
                : Math.round(mb) + " MB";
    }

    /** Janela de atualizacao no estilo do app: mascote, versao, o que
     *  a atualizacao traz, Atualizar depois / Atualizar agora. */
    private void showUpdateDialog(String ver, long size, String body,
                                  String url, String assetName) {
        if (isFinishing()) return;
        final FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(dark ? Color.argb(220, 0, 0, 0)
                : Color.argb(220, 255, 255, 255));
        overlay.setClickable(true);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(cardBg, 28));
        card.setPadding(dp(22), dp(20), dp(22), dp(20));
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-1, -2);
        cp.gravity = Gravity.CENTER;
        cp.setMargins(dp(22), dp(24), dp(22), dp(24));
        overlay.addView(card, cp);

        int dialogMascotDp = artDp(92, 126);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                dialogMascotDp, dialogMascotDp);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(dialogMascotDp), dp(dialogMascotDp));
        mp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(mascot, mp);
        TextView title = text("Atualização disponível", 24, fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(10), 0, dp(12));
        card.addView(title);
        TextView pillVer = pill("Nexo v" + ver, false);
        pillVer.setTextSize(14);
        LinearLayout.LayoutParams pv = new LinearLayout.LayoutParams(-2, -2);
        pv.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(pillVer, pv);
        TextView sub = text("Nova versão pronta para instalar"
                + (size > 0 ? " · " + formatSize(size) : ""), 15, muted, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(dp(6), dp(14), dp(6), 0);
        card.addView(sub);

        String notes = body == null ? "" : body.trim();
        TextView notesTitle = text("O que há de novo", 16, fg, true);
        notesTitle.setPadding(0, dp(18), 0, dp(6));
        card.addView(notesTitle);
        ScrollView ns = new ScrollView(this);
        TextView n = text(notes.isEmpty()
                ? "A página oficial não trouxe a lista de novidades desta versão."
                : notes, 14, muted, false);
        n.setLineSpacing(dp(2), 1f);
        ns.addView(n);
        card.addView(ns, new LinearLayout.LayoutParams(-1, dp(150)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView later = pill("Atualizar depois", false);
        TextView now = pill("Atualizar agora", true);
        later.setTextSize(14); now.setTextSize(14);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, -2, 1f);
        l1.setMargins(0, 0, dp(6), 0);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, -2, 1f);
        l2.setMargins(dp(6), 0, 0, 0);
        row.addView(later, l1);
        row.addView(now, l2);
        card.addView(row, lp(-1, -2, 20, 0));
        later.setOnClickListener(v -> {
            prefs().edit().putString("update_dismissed_version", ver).apply();
            Net.diag("atualizacao: v" + ver + " adiada pela pessoa");
            rootFrame.removeView(overlay);
            refreshUpdateButton();
        });
        now.setOnClickListener(v -> {
            rootFrame.removeView(overlay);
            startUpdateDownload(ver, size, url, assetName);
        });
        rootFrame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        now.requestFocus();
    }

    private void refreshOptionalChips() {
        if (audioChip != null) {
            audioChip.setText("Som no receptor (opcional): " + (audioToRx ? "ligado" : "desligado"));
            styleChip(audioChip, audioToRx);
        }
        if (touchChip != null) {
            touchChip.setText("Toque do receptor (opcional): " + (touchToTx ? "ligado" : "desligado"));
            styleChip(touchChip, touchToTx);
        }
        if (wifiTvChip != null) {
            wifiTvChip.setText("Modo TV por Wi-Fi: " + (wifiOnlyTv ? "ligado" : "desligado"));
            styleChip(wifiTvChip, wifiOnlyTv);
        }
        if (touchSendChip != null) {
            touchSendChip.setText("Enviar toque pro celular (opcional): "
                    + (touchSend ? "ligado" : "desligado"));
            styleChip(touchSendChip, touchSend);
        }
    }

    private void refreshQualityChips() {
        if (res540 == null) return;
        styleChip(res540, qualityMode == 0); styleChip(res720, qualityMode == 1);
        styleChip(resNitido, qualityMode == 2);
    }
    private void setQuality(int mode) {
        qualityMode = mode;
        maxWidth = mode == 0 ? 960 : mode == 2 ? 1280 : 1152;
        getSharedPreferences("nexo", MODE_PRIVATE).edit().putInt("quality", mode).apply();
        refreshQualityChips();
        Net.diag("qualidade transmissor modo=" + mode + " maxWidth=" + maxWidth);
    }

    private void refreshFpsChips() {
        if (fps24 == null) return;
        styleChip(fps24, fpsTarget == 24); styleChip(fps30, fpsTarget == 30);
        styleChip(fps60, fpsTarget == 60);
    }
    private void setFps(int fps) {
        fpsTarget = fps;
        getSharedPreferences("nexo", MODE_PRIVATE).edit().putInt("fps", fps).apply();
        refreshFpsChips();
        Net.diag("fps alvo transmissor=" + fps);
    }

    private void setMode(boolean tx) {
        transmitMode = tx;
        styleChip(modeTx, tx);
        styleChip(modeRx, !tx);
        txBox.setVisibility(tx ? View.VISIBLE : View.GONE);
        rxBox.setVisibility(tx ? View.GONE : View.VISIBLE);
        startBtn.setText(tx ? (SenderService.running ? "Parar transmissão" : "Transmitir")
                : (receiving ? "Parar de receber" : "Receber"));
        statusView.setText(tx ? "Dois aparelhos, um elo. Pelo cabo, sem atraso de Wi-Fi."
                : "Este aparelho vira a tela grande. Só decodifica, leve pra ele.");
    }

    private void refreshSenderState() {
        if (transmitMode) {
            startBtn.setText(SenderService.running ? "Parar transmissão" : "Transmitir");
            statsView.setText(SenderService.running ? SenderService.statsLine : "");
        }
        handler.postDelayed(this::refreshSenderState, 1000);
    }

    private void onStartPressed() {
        if (transmitMode) {
            if (SenderService.running) {
                startService(new Intent(this, SenderService.class).setAction(SenderService.ACTION_STOP));
                handler.postDelayed(() -> setMode(true), 500);
                return;
            }
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Permite o Nexo aparecer sobre outros apps: é pra tela "
                        + "preta e pro botão Parar transmissão no meio da tela do celular.",
                        Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception ignored) {}
                return;
            }
            if (audioToRx && Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Som no receptor pede permissão de microfone "
                        + "(é o jeito do Android liberar a captura do áudio do jogo; "
                        + "nada do ambiente é gravado).", Toast.LENGTH_LONG).show();
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 8);
                return;
            }
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), 42);
        } else {
            if (receiving) stopReceiving();
            else startReceiving();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 42) {
            if (res != RESULT_OK || data == null) {
                Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(this, SenderService.class);
            i.setAction(SenderService.ACTION_START);
            i.putExtra("resultCode", res);
            i.putExtra("data", data);
            i.putExtra("ip", ipField.getText().toString().trim());
            Net.diag("transmitir (celular host do cabo):\n" + Aoa.describe(this));
            i.putExtra("maxWidth", maxWidth);
            i.putExtra("qualityMode", qualityMode);
            i.putExtra("fps", fpsTarget);
            i.putExtra("black", blackScreen);
            i.putExtra("audio", audioToRx);
            i.putExtra("touch", touchToTx);
            i.putExtra("wifiOnly", wifiOnlyTv);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
            statusView.setText("Conectando pelo cabo…");
            handler.postDelayed(() -> setMode(true), 800);
        }
    }

    // ---------------- Receptor ----------------

    private volatile Aoa.Streams currentCable = null;
    private volatile Socket currentSock = null;

    private String aspectLabel() {
        return aspectMode == 0 ? "Esticar" : aspectMode == 2 ? "Cortar 16:9" : "Original";
    }

    private void refreshAspectChips() {
        if (aspectStretch != null) {
            styleChip(aspectStretch, aspectMode == 0);
            styleChip(aspectOriginal, aspectMode == 1);
            styleChip(aspectCrop, aspectMode == 2);
        }
        if (aspectCycle != null) aspectCycle.setText("Proporção: " + aspectLabel());
    }

    private void setAspectMode(int mode) {
        aspectMode = mode;
        getSharedPreferences("nexo", MODE_PRIVATE).edit().putInt("aspect", mode).apply();
        refreshAspectChips();
        applyAspectLayout();
        Net.diag("proporcao do receptor: " + aspectLabel());
    }

    /** Aplica a proporcao escolhida sem distorcer (exceto Esticar):
     *  Original = maior retangulo da proporcao do video dentro da tela;
     *  Cortar 16:9 = area 16:9 preenchida pelo video em tamanho maior,
     *  bordas cortadas pelo quadro de recorte. TextureView (nao
     *  SurfaceView) pra o recorte das bordas funcionar no tablet. */
    private void applyAspectLayout() {
        // Captura referencias locais: o post pode rodar depois de
        // Parar anular os campos (v0.10: NPE em rxFrame.getWidth()).
        final FrameLayout frame = rxFrame;
        final FrameLayout clip = rxClip;
        final TextureView surface = rxSurface;
        if (frame == null || clip == null || surface == null) return;
        frame.post(() -> {
            if (!receiving || rxFrame != frame || rxClip != clip || rxSurface != surface) return;
            int cw = frame.getWidth(), ch = frame.getHeight();
            if (cw <= 0 || ch <= 0) return;
            double va = (rxVideoW > 0 && rxVideoH > 0)
                    ? (double) rxVideoW / rxVideoH : 16.0 / 9.0;
            int clipW, clipH, surfW, surfH;
            if (aspectMode == 0) {
                clipW = cw; clipH = ch; surfW = cw; surfH = ch;
            } else if (aspectMode == 1) {
                if (cw / (double) ch > va) { clipH = ch; clipW = (int) Math.round(ch * va); }
                else { clipW = cw; clipH = (int) Math.round(cw / va); }
                surfW = clipW; surfH = clipH;
            } else {
                double target = 16.0 / 9.0;
                if (cw / (double) ch > target) { clipH = ch; clipW = (int) Math.round(ch * target); }
                else { clipW = cw; clipH = (int) Math.round(cw / target); }
                // Video em tamanho de cobrir a area 16:9, centrado: o
                // que passa das bordas e cortado, sem distorcao.
                if (clipW / (double) clipH > va) { surfW = clipW; surfH = (int) Math.round(clipW / va); }
                else { surfH = clipH; surfW = (int) Math.round(clipH * va); }
            }
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                    Math.max(1, clipW), Math.max(1, clipH));
            cp.gravity = Gravity.CENTER;
            clip.setLayoutParams(cp);
            FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                    Math.max(1, surfW), Math.max(1, surfH));
            sp.gravity = Gravity.CENTER;
            surface.setLayoutParams(sp);
        });
    }

    private void startReceiving() {
        if (receiving) { Net.diag("startReceiving ignorado: ja recebendo"); return; }
        receiving = true;
        final int gen = ++rxGeneration;
        rxState = 0; rxLastActivityMs = 0;
        rxFrames = 0; rxBytes = 0; rxDropped = 0; rxRendered = 0; rxRenderDropped = 0;
        rxPingMs = -1; rxTransport = ""; lastRxTick = 0; lastRxBeat = 0;
        Net.diag("receptor iniciado");
        setMode(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        rxFrame = frame;
        rxClip = new FrameLayout(this);
        rxClip.setClipChildren(true);
        rxClip.setClipToPadding(true);
        frame.addView(rxClip, new FrameLayout.LayoutParams(-1, -1));
        rxSurface = new TextureView(this);
        rxSurface.setOpaque(true); // composicao mais barata no tablet fraco
        rxClip.addView(rxSurface, new FrameLayout.LayoutParams(-1, -1));
        frame.addOnLayoutChangeListener((v, l, tp, r, b, ol, ot, orr, ob) -> applyAspectLayout());
        rxStats = text("Esperando o celular pelo cabo…", 15, Color.WHITE, true);
        rxStats.setGravity(Gravity.CENTER);
        rxStats.setBackground(rounded(Color.argb(170, 0, 0, 0), 24));
        rxStats.setPadding(dp(20), dp(14), dp(20), dp(14));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-2, -2);
        sp.gravity = Gravity.CENTER;
        frame.addView(rxStats, sp);
        rxWarn = text("", 16, Color.WHITE, true);
        rxWarn.setGravity(Gravity.CENTER);
        rxWarn.setBackground(rounded(Color.argb(210, 160, 0, 0), 24));
        rxWarn.setPadding(dp(20), dp(12), dp(20), dp(12));
        rxWarn.setVisibility(View.GONE);
        FrameLayout.LayoutParams wp = new FrameLayout.LayoutParams(-2, -2);
        wp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        wp.setMargins(dp(16), dp(64), dp(16), dp(16));
        frame.addView(rxWarn, wp);
        hudVisible = true;
        TextView stop = pill("Parar", true);
        rxStopBtn = stop;
        FrameLayout.LayoutParams stp = new FrameLayout.LayoutParams(-2, -2);
        stp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        stp.setMargins(0, 0, 0, dp(24));
        frame.addView(stop, stp);
        stop.setOnClickListener(v -> stopReceiving());
        aspectCycle = pill("Proporção: " + aspectLabel(), false);
        aspectCycle.setTextSize(13);
        FrameLayout.LayoutParams acp = new FrameLayout.LayoutParams(-2, -2);
        acp.gravity = Gravity.BOTTOM | Gravity.END;
        acp.setMargins(0, 0, dp(16), dp(24));
        frame.addView(aspectCycle, acp);
        aspectCycle.setOnClickListener(v -> setAspectMode((aspectMode + 1) % 3));
        View.OnTouchListener rxTouch = (v, ev) -> onRxTouch(ev);
        frame.setOnTouchListener(rxTouch);
        rxClip.setOnTouchListener(rxTouch);
        rxSurface.setOnTouchListener(rxTouch);
        rootFrame.addView(frame, new FrameLayout.LayoutParams(-1, -1));
        rxSurface.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (rxVideoW > 0 && rxVideoH > 0) st.setDefaultBufferSize(rxVideoW, rxVideoH);
                rxSurfaceTexture = st;
                rxSurf = new Surface(st);
                Net.diag("superficie do receptor criada");
                applyAspectLayout();
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { applyAspectLayout(); }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                // NAO devolver true com o decoder ainda renderizando nela:
                // liberar a SurfaceTexture por baixo do codec pode travar
                // o tablet. Devolve false e libera a mao, fora da main,
                // so depois que o decoder parar (ou estourar o prazo).
                final Surface surf = rxSurf;
                if (rxSurfaceTexture == st) rxSurfaceTexture = null;
                rxSurf = null;
                Net.diag("superficie do receptor destruida; liberacao adiada pro fim do decoder");
                runCleanup("superficie", () -> {
                    awaitDecoderCleanup(3000);
                    try { if (surf != null) surf.release(); } catch (Exception ignored) {}
                    try { st.release(); } catch (Exception ignored) {}
                });
                return false;
            }
            public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
        applyAspectLayout();
        rxThread = new Thread(() -> receiverLoop(gen), "nexo-rx");
        rxThread.setPriority(Thread.MAX_PRIORITY);
        rxThread.setDaemon(true);
        rxThread.start();
        handler.postDelayed(() -> rxStatsTick(gen), 1000);
    }

    /** Toque no receptor: sem enviar toque, um toque mostra/esconde o
     *  HUD (como antes). Com "Enviar toque" ligado, tocar/arrastar vai
     *  pro celular (coordenadas normalizadas da imagem exibida) e dois
     *  dedos mostram/escondem o HUD. */
    private boolean onRxTouch(android.view.MotionEvent ev) {
        int action = ev.getActionMasked();
        if (!touchSend) {
            if (action == android.view.MotionEvent.ACTION_UP) toggleHud();
            return true;
        }
        if (action == android.view.MotionEvent.ACTION_POINTER_DOWN
                && ev.getPointerCount() >= 2) {
            if (touchForwarding) { sendTouch(3, ev); touchForwarding = false; }
            toggleHud();
            return true;
        }
        if (ev.getPointerCount() > 1) return true;
        long now = System.currentTimeMillis();
        switch (action) {
            case android.view.MotionEvent.ACTION_DOWN:
                touchForwarding = true;
                sendTouch(0, ev);
                lastTouchSent = now;
                break;
            case android.view.MotionEvent.ACTION_MOVE:
                if (touchForwarding && now - lastTouchSent >= 16) {
                    lastTouchSent = now;
                    sendTouch(1, ev);
                }
                break;
            case android.view.MotionEvent.ACTION_UP:
                if (touchForwarding) sendTouch(2, ev);
                touchForwarding = false;
                break;
            case android.view.MotionEvent.ACTION_CANCEL:
                if (touchForwarding) sendTouch(3, ev);
                touchForwarding = false;
                break;
        }
        return true;
    }

    private void sendTouch(int action, android.view.MotionEvent ev) {
        SessionWriter w = currentWriter;
        if (w == null || rxSurface == null) return;
        int[] loc = new int[2];
        rxSurface.getLocationOnScreen(loc);
        int[] floc = new int[2];
        if (rxFrame != null) rxFrame.getLocationOnScreen(floc);
        float surfW = Math.max(1, rxSurface.getWidth());
        float surfH = Math.max(1, rxSurface.getHeight());
        // ev vem em coordenadas da view tocada; converte pra tela e
        // normaliza pela area da imagem (proporcao/corte incluidos).
        float screenX = ev.getRawX(), screenY = ev.getRawY();
        float nx = (screenX - loc[0]) / surfW;
        float ny = (screenY - loc[1]) / surfH;
        nx = Math.max(0f, Math.min(1f, nx));
        ny = Math.max(0f, Math.min(1f, ny));
        java.nio.ByteBuffer pkt = java.nio.ByteBuffer.allocate(10);
        pkt.put((byte) 'T'); pkt.put((byte) action);
        pkt.putFloat(nx); pkt.putFloat(ny);
        w.send(pkt.array());
    }

    private int ownBatteryPct() {
        try {
            android.content.Intent bi = registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int level = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                int scale = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) return Math.round(level * 100f / scale);
            }
        } catch (Exception ignored) {}
        return -1;
    }
    private boolean ownCharging() {
        try {
            android.content.Intent bi = registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) {
                int st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                return st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Aviso de bateria baixa na tela grande: celular (token da
     *  sessao) e este aparelho. Fica visivel mesmo com HUD oculto. */
    private void refreshBatteryWarn() {
        if (rxWarn == null) return;
        StringBuilder sb = new StringBuilder();
        if (senderBattery >= 0 && senderBattery <= 20 && !senderCharging)
            sb.append("Bateria do celular em ").append(senderBattery)
              .append("% — liga na tomada pra não desligar no meio do jogo.");
        int own = ownBatteryPct();
        if (own >= 0 && own <= 15 && !ownCharging()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("Bateria deste aparelho em ").append(own).append("%.");
        }
        if (sb.length() == 0) {
            if (rxWarn.getVisibility() != View.GONE) rxWarn.setVisibility(View.GONE);
        } else {
            rxWarn.setText(sb.toString());
            rxWarn.setVisibility(View.VISIBLE);
        }
    }

    /** Toque na tela do receptor esconde/mostra TODO o HUD:
     *  números, botão Parar e botão Proporção. */
    private void toggleHud() {
        hudVisible = !hudVisible;
        int vis = hudVisible ? View.VISIBLE : View.GONE;
        if (rxStats != null) rxStats.setVisibility(vis);
        if (rxStopBtn != null) rxStopBtn.setVisibility(vis);
        if (aspectCycle != null) aspectCycle.setVisibility(vis);
        Net.diag("HUD do receptor " + (hudVisible ? "visivel" : "oculto"));
    }

    private long lastRxFrames = 0, lastRxBytes = 0, lastRxTick = 0, lastRxBeat = 0;

    /** Limpeza pesada (fechar cabo/socket, parar decoder, liberar
     *  superficie) NUNCA na thread principal: qualquer um desses pode
     *  bloquear num aparelho fraco e vira ANR/travamento total. */
    private void runCleanup(String what, Runnable r) {
        Thread t = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try { r.run(); } catch (Exception e) {
                Net.diag("limpeza " + what + " erro: " + e);
            }
            long dt = System.currentTimeMillis() - t0;
            if (dt > 500) Net.diag("limpeza " + what + " levou " + dt + "ms (fora da main)");
        }, "nexo-cleanup-" + what);
        t.setDaemon(true);
        t.start();
    }

    /** Para/libera o decoder numa thread descartavel. Se o codec
     *  travar no stop (acontece com superficie destruida), quem
     *  espera e so essa thread; a sessao e a tela seguem livres. */
    private java.util.concurrent.CountDownLatch releaseDecoderAsync(
            final MediaCodec decoder, String why) {
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        if (decoder == null) { latch.countDown(); return latch; }
        decoderCleanupLatch = latch;
        if (currentDecoder == decoder) currentDecoder = null;
        runCleanup("decoder-" + why, () -> {
            try { decoder.stop(); } catch (Exception ignored) {}
            try { decoder.release(); } catch (Exception ignored) {}
            latch.countDown();
        });
        return latch;
    }

    private boolean awaitDecoderCleanup(long timeoutMs) {
        java.util.concurrent.CountDownLatch latch = decoderCleanupLatch;
        if (latch == null) return true;
        try { return latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { return false; }
    }

    private void closeSessionAsync(final Aoa.Streams streams, final Socket sock, String why) {
        if (streams == null && sock == null) return;
        runCleanup("sessao-" + why, () -> {
            try { if (streams != null) streams.close(); } catch (Exception ignored) {}
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
        });
    }

    /** Tela honesta de espera: HUD sempre visivel (Parar alcancavel),
     *  numeros no centro. Chamado so na main. */
    private void showRxWaiting(String title, boolean fallen) {
        if (!receiving || rxStats == null) return;
        rxState = fallen ? 2 : 0;
        hudVisible = true;
        rxStats.setVisibility(View.VISIBLE);
        if (rxStopBtn != null) rxStopBtn.setVisibility(View.VISIBLE);
        if (aspectCycle != null) aspectCycle.setVisibility(View.VISIBLE);
        FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) rxStats.getLayoutParams();
        sp.gravity = Gravity.CENTER;
        sp.setMargins(dp(16), 0, dp(16), 0);
        rxStats.setLayoutParams(sp);
        rxStats.setText(title + "\nEsperando o celular reconectar pelo cabo…"
                + "\nToca em Parar pra voltar.");
        lastRxTick = 0;
    }

    /** Sessao caiu: registra, zera contadores e mostra espera.
     *  Nao fecha nada aqui (quem chamou ja esta fora da main ou
     *  agenda o fechamento); a tela nunca fica congelada no ultimo
     *  quadro fingindo que esta recebendo. */
    private void onSessionFallen(int gen, String transport, String reason) {
        if (gen != rxGeneration || !receiving) return;
        Net.diag("receptor: sessao " + transport + " caiu (" + reason
                + "); esperando reconectar, tela livre");
        rxFrames = 0; rxBytes = 0; rxPingMs = -1; rxTransport = "";
        rxLastActivityMs = 0;
        handler.post(() -> {
            if (gen == rxGeneration && receiving)
                showRxWaiting("Sessão caiu.", true);
        });
    }

    private void rxStatsTick(int gen) {
        if (!receiving || gen != rxGeneration) return;
        long now = System.currentTimeMillis();
        // Watchdog: keepalive do transmissor e de 1s; 4s sem nenhum
        // byte = sessao morta, mesmo se a leitura do cabo estiver
        // bloqueada pra sempre sem devolver erro (gadget MediaTek).
        if (rxState == 1 && rxLastActivityMs > 0 && now - rxLastActivityMs > 4000) {
            Net.diag("watchdog receptor: sem dados ha " + (now - rxLastActivityMs)
                    + "ms; declarando queda e fechando o canal fora da main");
            Aoa.Streams streams = currentCable; Socket sock = currentSock;
            onSessionFallen(gen, rxTransport, "sem dados (watchdog)");
            closeSessionAsync(streams, sock, "watchdog");
        }
        if (rxState == 1 && lastRxTick > 0 && rxStats != null && rxFrames > 0) {
            double dt = (now - lastRxTick) / 1000.0;
            double fps = Math.max(0, (rxFrames - lastRxFrames) / dt);
            double mbps = Math.max(0, (rxBytes - lastRxBytes) * 8 / dt / 1e6);
            rxStats.setText(String.format(Locale.US,
                    "%s · %.0f fps · %.1f Mbps · atraso ~%s · descartados %d · velhos pulados %d",
                    rxTransport, fps, mbps,
                    rxPingMs >= 0 ? rxPingMs + " ms" : "—", rxDropped, rxRenderDropped)
                    + (senderBattery >= 0 ? " · celular " + senderBattery + "%"
                            + (senderCharging ? " carregando" : "") : ""));
            FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) rxStats.getLayoutParams();
            if (sp.gravity != (Gravity.TOP | Gravity.CENTER_HORIZONTAL)) {
                sp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                sp.setMargins(0, dp(16), 0, 0);
                rxStats.setLayoutParams(sp);
            }
        }
        // v0.12: nada de enumerar USB/rede aqui. A v0.11 chamava
        // Aoa.describe() a cada segundo na main enquanto esperava;
        // durante re-enumeracao USB isso pode segurar a tela.
        refreshBatteryWarn();
        lastRxFrames = rxFrames; lastRxBytes = rxBytes; lastRxTick = now;
        if (rxState == 1 && rxFrames > 0 && now - lastRxBeat >= 5000) {
            lastRxBeat = now;
            Net.diag("receptor vivo: " + rxFrames + " quadros exibidos=" + rxRendered + " velhosPulados=" + rxRenderDropped + " descartados=" + rxDropped + " via " + rxTransport);
        }
        handler.postDelayed(() -> rxStatsTick(gen), 1000);
    }

    private void stopReceiving() {
        if (!receiving && rxFrame == null) return;
        Net.diag("receptor parado pelo usuario");
        // Invalida threads/callbacks velhos antes de qualquer coisa;
        // a main so mexe na tela. Fechar cabo/socket/decoder vai pra
        // thread de limpeza: na v0.11 isso rodava aqui e podia travar.
        rxGeneration++;
        receiving = false;
        rxState = 0; rxLastActivityMs = 0;
        final Aoa.Streams streams = currentCable; currentCable = null;
        final Socket sock = currentSock; currentSock = null;
        final MediaCodec decoder = currentDecoder;
        final ServerSocket server = rxServer; rxServer = null;
        final DatagramSocket discovery = rxDiscovery; rxDiscovery = null;
        closeSessionAsync(streams, sock, "parar");
        if (decoder != null) releaseDecoderAsync(decoder, "parar");
        runCleanup("servidores", () -> {
            try { if (server != null) server.close(); } catch (Exception ignored) {}
            try { if (discovery != null) discovery.close(); } catch (Exception ignored) {}
        });
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (rootFrame != null)
            while (rootFrame.getChildCount() > 1) rootFrame.removeViewAt(rootFrame.getChildCount() - 1);
        rxFrame = null; rxClip = null; rxSurface = null; aspectCycle = null; rxStopBtn = null;
        rxStats = null; rxWarn = null; currentWriter = null;
        senderBattery = -1; lastRxTick = 0; lastRxBeat = 0;
        rxFrames = 0; rxBytes = 0; rxTransport = "";
        setMode(false);
    }

    private String localIps() {
        StringBuilder sb = new StringBuilder();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.getHostAddress() != null && a.getHostAddress().contains(".")) {
                        if (sb.length() > 0) sb.append("  ");
                        sb.append(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {}
        return sb.length() == 0 ? "sem rede ainda" : sb.toString();
    }

    private void receiverLoop(final int gen) {
        try { android.os.Process.setThreadPriority(-8); } catch (Exception ignored) {} // URGENT_DISPLAY
        Net.lastDiag = "";
        Net.diag("Nexo v0.16 receptor (tablet = acessorio do cabo)");
        Net.diag("interfaces:\n" + Net.describe());
        Net.diag(Aoa.describe(this));
        // Caminho principal: cabo AOA. O celular (host) coloca este
        // tablet em modo acessorio; aqui so esperamos e abrimos os fluxos.
        Thread aoaThread = new Thread(() -> {
            while (receiving && gen == rxGeneration) {
                Aoa.Streams streams = null;
                try {
                    streams = Aoa.accessoryConnect(this, () -> receiving && gen == rxGeneration);
                    if (streams == null) break;
                    currentCable = streams;
                    Net.diag("AOA acessorio conectado, esperando video");
                    if (!rxBusy.compareAndSet(false, true)) {
                        Net.diag("AOA ignorado: ja recebendo por outro transporte");
                        final Aoa.Streams dup = streams; streams = null;
                        closeSessionAsync(dup, null, "duplicado");
                        Thread.sleep(2000);
                        continue;
                    }
                    long t0 = System.currentTimeMillis();
                    try { handleSender(streams.in, streams.out, "cabo USB (AOA)", gen); }
                    catch (Exception e) {
                        Net.diag("sessao cabo CAIU apos " + (System.currentTimeMillis() - t0)
                                + "ms, " + rxFrames + " quadros. Motivo: " + e);
                        if (receiving && gen == rxGeneration)
                            onSessionFallen(gen, "cabo USB (AOA)", String.valueOf(e.getMessage()));
                    }
                    finally {
                        rxBusy.set(false);
                        if (currentCable == streams) currentCable = null;
                    }
                } catch (Exception e) {
                    Net.diag("AOA acessorio erro: " + e.getMessage());
                    if (receiving && gen == rxGeneration && rxState == 1)
                        onSessionFallen(gen, "cabo USB (AOA)", String.valueOf(e.getMessage()));
                    // Reabre rapido: agora cada quadro tem marca e o
                    // receptor pede ressincronia (R) ao transmissor,
                    // entao ler o meio do fluxo nao dessincroniza mais.
                    try { Thread.sleep(500); } catch (Exception ignored) {}
                } finally {
                    // Fechar fd de acessorio pode bloquear: fora daqui
                    // tambem, pra reabertura nao ficar refem do fechamento.
                    if (streams != null) closeSessionAsync(streams, null, "fim-sessao-cabo");
                }
            }
        }, "nexo-aoa-rx");
        aoaThread.setDaemon(true);
        aoaThread.start();
        // Descoberta: responde broadcast do celular com nosso IP (via endereco de origem)
        Thread discovery = new Thread(() -> {
            try (DatagramSocket ds = new DatagramSocket(DISCOVERY_PORT)) {
                rxDiscovery = ds;
                ds.setBroadcast(true);
                ds.setSoTimeout(1000); // acorda pra ver se parou; nao bloqueia pra sempre
                byte[] buf = new byte[512];
                while (receiving && gen == rxGeneration) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try { ds.receive(p); }
                    catch (java.net.SocketTimeoutException e) { continue; }
                    String msg = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    if (msg.startsWith("NEXO?")) {
                        byte[] out = ("NEXO! " + Net.payload()).getBytes("UTF-8");
                        ds.send(new DatagramPacket(out, out.length, p.getAddress(), p.getPort()));
                    }
                }
            } catch (Exception ignored) {}
        }, "nexo-discovery");
        discovery.setDaemon(true);
        discovery.start();

        try (ServerSocket server = new ServerSocket(PORT)) {
            rxServer = server;
            server.setSoTimeout(1000);
            while (receiving && gen == rxGeneration) {
                Socket sock;
                try { sock = server.accept(); }
                catch (java.net.SocketTimeoutException e) { continue; }
                sock.setTcpNoDelay(true);
                Net.diag("conexao Wi-Fi de " + sock.getRemoteSocketAddress()
                        + " em " + sock.getLocalSocketAddress());
                if (!rxBusy.compareAndSet(false, true)) {
                    Net.diag("Wi-Fi ignorado: ja recebendo pelo cabo");
                    try { sock.close(); } catch (Exception ignored) {}
                    continue;
                }
                currentSock = sock;
                long t0 = System.currentTimeMillis();
                try { handleSender(sock.getInputStream(), sock.getOutputStream(),
                        "Wi-Fi " + sock.getInetAddress().getHostAddress(), gen); } catch (Exception e) {
                    Net.diag("sessao Wi-Fi CAIU apos " + (System.currentTimeMillis() - t0)
                            + "ms, " + rxFrames + " quadros. Motivo: " + e);
                    if (receiving && gen == rxGeneration)
                        onSessionFallen(gen, "Wi-Fi", String.valueOf(e.getMessage()));
                } finally {
                    rxBusy.set(false);
                    if (currentSock == sock) currentSock = null;
                    closeSessionAsync(null, sock, "fim-sessao-wifi");
                }
            }
        } catch (Exception e) {
            if (receiving && gen == rxGeneration) {
                Net.diag("receptor Wi-Fi erro: " + e);
                onSessionFallen(gen, "Wi-Fi", String.valueOf(e.getMessage()));
            }
        }
    }


    /** Decoder de baixa latencia: LOW_LATENCY (nao segura quadros alem
     *  do exigido pelo padrao), LATENCY 0, PRIORITY 0 realtime e
     *  OPERATING_RATE no fps da sessao (minimo 30). Direto na Surface
     *  do TextureView, sem copia pra memoria. */
    private MediaCodec createDecoder(int w, int h, int hdrFps) throws Exception {
        // Decoder anterior pode estar parando numa thread de limpeza
        // na mesma superficie: espera com prazo (esta thread nao e a
        // main). Se estourar, tenta mesmo assim e o erro vira queda
        // com tela de espera, nunca travamento.
        if (!awaitDecoderCleanup(2000))
            Net.diag("decoder anterior ainda liberando apos 2s; tentando criar o novo");
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        if (Build.VERSION.SDK_INT >= 30) {
            try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Exception ignored) {}
            try { fmt.setInteger(MediaFormat.KEY_LATENCY, 0); } catch (Exception ignored) {}
        }
        try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Exception ignored) {}
        try { fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.max(30, hdrFps)); } catch (Exception ignored) {}
        MediaCodec decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        decoder.configure(fmt, rxSurf, null, 0);
        decoder.start();
        Net.diag("decoder iniciado " + w + "x" + h + " codec=" + decoder.getName());
        return decoder;
    }

    /** Leitura com prazo: uma bomba le o canal (que pode bloquear pra
     *  sempre quando a sessao cai, sem erro nem EOF) e entrega numa
     *  fila; quem consome espera com timeout e declara a queda em
     *  ~4,5s sem bytes. A bomba velha e daemon e descartada. */
    private final class TimedInput extends java.io.InputStream {
        private final java.util.concurrent.ArrayBlockingQueue<byte[]> queue =
                new java.util.concurrent.ArrayBlockingQueue<>(512);
        private volatile boolean closed = false;
        private volatile String error = null;
        private volatile boolean gotData = false;
        private volatile long lastByteAt = System.currentTimeMillis();
        private byte[] cur = null; private int pos = 0;
        private final int gen;
        TimedInput(final java.io.InputStream raw, final int gen) {
            this.gen = gen;
            Thread pump = new Thread(() -> {
                byte[] buf = new byte[16384];
                try {
                    while (!closed && gen == rxGeneration && receiving) {
                        int n = raw.read(buf);
                        if (n < 0) break;
                        if (n == 0) continue;
                        gotData = true;
                        lastByteAt = System.currentTimeMillis();
                        rxLastActivityMs = lastByteAt;
                        byte[] chunk = java.util.Arrays.copyOf(buf, n);
                        while (!closed && gen == rxGeneration
                                && !queue.offer(chunk, 250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            // fila cheia = decoder atrasado; segura a bomba
                            // (contrapressao), mas acorda pra ver se fechou
                        }
                    }
                } catch (Exception e) {
                    if (!closed && gen == rxGeneration && receiving) error = String.valueOf(e);
                } finally {
                    queue.offer(new byte[0]); // EOF
                }
            }, "nexo-rx-pump");
            pump.setDaemon(true);
            pump.start();
        }
        @Override public int read() throws java.io.IOException {
            byte[] one = new byte[1];
            int r = read(one, 0, 1);
            return r < 0 ? -1 : one[0] & 0xFF;
        }
        @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
            while (cur == null || pos >= cur.length) {
                if (closed) throw new java.io.IOException("leitura fechada (sessao encerrada)");
                if (gen != rxGeneration || !receiving)
                    throw new java.io.IOException("sessao substituida/parada");
                byte[] chunk;
                try { chunk = queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { throw new java.io.IOException("leitura interrompida"); }
                if (chunk == null) {
                    // Relogio local: o watchdog zera o global ao declarar
                    // a queda, e isso nao pode desligar este prazo.
                    long idle = System.currentTimeMillis() - lastByteAt;
                    // Antes do primeiro byte, prazo longo (esperando o
                    // transmissor comecar); depois, keepalive de 1s
                    // garante que 4,5s sem nada e queda de verdade.
                    long limit = gotData ? 4500 : 20000;
                    if (idle > limit)
                        throw new java.io.IOException("sem dados ha " + idle
                                + "ms (sessao caiu sem avisar)");
                    continue;
                }
                if (chunk.length == 0) {
                    if (error != null) throw new java.io.IOException(error);
                    return -1;
                }
                cur = chunk; pos = 0;
            }
            int n = Math.min(len, cur.length - pos);
            System.arraycopy(cur, pos, b, off, n);
            pos += n;
            return n;
        }
        @Override public void close() { closed = true; }
    }

    /** Eco/pedido de ressincronia numa fila: escrever no cabo morto
     *  pode bloquear; quem bloqueia e esta thread descartavel, nao
     *  a sessao. Fila cheia = descarta (eco velho nao serve). */
    private final class SessionWriter {
        private final java.util.concurrent.ArrayBlockingQueue<byte[]> queue =
                new java.util.concurrent.ArrayBlockingQueue<>(64);
        private volatile boolean closed = false;
        SessionWriter(final java.io.OutputStream raw, final int gen) {
            Thread t = new Thread(() -> {
                try {
                    while (!closed && gen == rxGeneration && receiving) {
                        byte[] msg = queue.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (msg == null) continue;
                        raw.write(msg);
                        raw.flush();
                    }
                } catch (Exception e) {
                    if (!closed && gen == rxGeneration && receiving)
                        Net.diag("escrita de eco falhou: " + e);
                }
            }, "nexo-rx-writer");
            t.setDaemon(true);
            t.start();
        }
        void send(byte[] msg) { if (!closed) queue.offer(msg); }
        void sendByte(int b) { send(new byte[]{(byte) b}); }
        void close() { closed = true; }
    }

    /** Tokens opcionais do cabecalho (bat/chg/audio/touch). */
    private void parseSessionTokens(String[] parts) {
        for (String part : parts) {
            try {
                if (part.startsWith("bat=")) {
                    int v = Integer.parseInt(part.substring(4));
                    if (v != senderBattery) {
                        senderBattery = v;
                        Net.diag("bateria do celular: " + v + "%");
                    }
                } else if (part.startsWith("chg=")) {
                    senderCharging = "1".equals(part.substring(4));
                }
            } catch (Exception ignored) {}
        }
        handler.post(this::refreshBatteryWarn);
    }

    /** Som opcional no receptor: AAC do transmissor decodificado e
     *  tocado com fila curta (atraso pequeno; fila cheia descarta o
     *  velho). Thread propria: audio nunca segura o video. */
    private final class AudioPlayer {
        private final java.util.concurrent.ArrayBlockingQueue<byte[]> queue =
                new java.util.concurrent.ArrayBlockingQueue<>(24);
        private volatile boolean closed = false;
        private MediaCodec decoder = null;
        private android.media.AudioTrack track = null;
        private int sampleRate = 48000, channels = 2;
        private byte[] csd = null;
        private long played = 0;

        AudioPlayer(final int gen) {
            Thread t = new Thread(() -> {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                byte[] pcm = new byte[16384];
                while (!closed && gen == rxGeneration && receiving) {
                    byte[] pkt;
                    try { pkt = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS); }
                    catch (InterruptedException e) { break; }
                    if (pkt == null) { drain(info, pcm); continue; }
                    if (pkt.length > 0 && pkt[0] == 1) { // config
                        sampleRate = java.nio.ByteBuffer.wrap(pkt, 1, 4).getInt();
                        channels = pkt[5];
                        csd = java.util.Arrays.copyOfRange(pkt, 6, pkt.length);
                        restart();
                        continue;
                    }
                    if (decoder == null) continue;
                    try {
                        int idx = decoder.dequeueInputBuffer(3000);
                        if (idx < 0) continue;
                        ByteBuffer ib = decoder.getInputBuffer(idx);
                        ib.clear();
                        int len = pkt.length - 1;
                        int total = 0;
                        if (csd != null && csd.length <= ib.capacity()) {
                            ib.put(csd); total += csd.length;
                        }
                        int put = Math.min(len, ib.remaining());
                        ib.put(pkt, 1, put); total += put;
                        decoder.queueInputBuffer(idx, 0, total,
                                System.nanoTime() / 1000, 0);
                        csd = null;
                    } catch (Exception e) {
                        Net.diag("audio receptor fila erro: " + e);
                    }
                    drain(info, pcm);
                }
                releaseAll();
            }, "nexo-audio-rx");
            t.setDaemon(true);
            t.start();
        }
        private void restart() {
            releaseAll();
            try {
                MediaFormat fmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
                decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                decoder.configure(fmt, null, null, 0);
                decoder.start();
                int chMask = channels == 1
                        ? android.media.AudioFormat.CHANNEL_OUT_MONO
                        : android.media.AudioFormat.CHANNEL_OUT_STEREO;
                int minBuf = android.media.AudioTrack.getMinBufferSize(sampleRate, chMask,
                        android.media.AudioFormat.ENCODING_PCM_16BIT);
                android.media.AudioTrack.Builder b = new android.media.AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_GAME)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new android.media.AudioFormat.Builder()
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(chMask)
                                .build())
                        .setBufferSizeInBytes(Math.max(minBuf, 8192))
                        .setTransferMode(android.media.AudioTrack.MODE_STREAM);
                if (Build.VERSION.SDK_INT >= 26)
                    b.setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                track = b.build();
                track.play();
                Net.diag("audio receptor ligado: " + sampleRate + "Hz " + channels
                        + " canais codec=" + decoder.getName());
            } catch (Exception e) {
                Net.diag("audio receptor nao ligou (video continua): " + e);
                releaseAll();
            }
        }
        private void drain(MediaCodec.BufferInfo info, byte[] pcm) {
            if (decoder == null || track == null) return;
            try {
                int idx;
                while ((idx = decoder.dequeueOutputBuffer(info, 0)) >= 0) {
                    ByteBuffer ob = decoder.getOutputBuffer(idx);
                    if (info.size > 0) {
                        if (pcm.length < info.size) pcm = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(pcm, 0, info.size);
                        track.write(pcm, 0, info.size);
                        if (++played == 1) Net.diag("primeiro audio tocado no receptor");
                    }
                    decoder.releaseOutputBuffer(idx, false);
                }
            } catch (Exception ignored) {}
        }
        private void releaseAll() {
            try { if (track != null) { track.stop(); track.release(); } } catch (Exception ignored) {}
            track = null;
            try { if (decoder != null) { decoder.stop(); decoder.release(); } } catch (Exception ignored) {}
            decoder = null;
        }
        void offerConfig(byte[] data, int len) {
            byte[] pkt = new byte[1 + len];
            pkt[0] = 1;
            System.arraycopy(data, 0, pkt, 1, len);
            if (!queue.offer(pkt)) { queue.poll(); queue.offer(pkt); }
        }
        void offerData(byte[] data, int len) {
            byte[] pkt = new byte[1 + len];
            pkt[0] = 0;
            System.arraycopy(data, 0, pkt, 1, len);
            if (!queue.offer(pkt)) { queue.poll(); queue.offer(pkt); } // velho fora
        }
        void close() { closed = true; }
    }

    private void handleSender(java.io.InputStream rawIn, java.io.OutputStream rawOut,
                              String transport, final int gen) throws Exception {
        rxTransport = transport;
        rxLastActivityMs = System.currentTimeMillis();
        Net.diag("recebendo via " + transport + ", esperando cabecalho");
        final TimedInput timed = new TimedInput(rawIn, gen);
        final SessionWriter writer = new SessionWriter(rawOut, gen);
        currentWriter = writer;
        final AudioPlayer audioPlayer = new AudioPlayer(gen);
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(timed, 16384));
        MediaCodec decoder = null;
        try {
        // Avisa o transmissor que (re)abrimos o canal: ele reenvia
        // cabecalho de sessao + config + quadro-chave. Na v0.5 o
        // receptor reabria mudo e varria o meio do fluxo ate desistir.
        writer.sendByte('R');
        // Cabecalho "NEXO1 largura altura\n". Procura a marca byte a
        // byte: se a sessao anterior caiu no meio do fluxo, ressincroniza
        // no proximo cabecalho em vez de interpretar binario como texto.
        String magic = "NEXO1 ";
        int matched = 0, skipped = 0, c;
        while (matched < magic.length()) {
            c = in.read();
            if (c < 0) throw new java.io.EOFException("fluxo fechou antes do cabecalho"
                    + " (pulados " + skipped + " bytes)");
            if (c == magic.charAt(matched)) matched++;
            else { matched = (c == magic.charAt(0)) ? 1 : 0; skipped++; }
            if (skipped > 0 && skipped % 1000000 == 0)
                Net.diag("procurando cabecalho NEXO1: " + skipped + " bytes pulados");
            if (skipped > 20000000) throw new java.io.IOException(
                    "sem cabecalho NEXO1 apos " + skipped + " bytes (dessincronizado)");
        }
        StringBuilder hb = new StringBuilder();
        while ((c = in.read()) >= 0 && c != '\n') hb.append((char) c);
        String[] parts = hb.toString().trim().split(" ");
        int w = Integer.parseInt(parts[0]), h = Integer.parseInt(parts[1]);
        int hdrFps = parts.length >= 3 ? Integer.parseInt(parts[2]) : 0;
        parseSessionTokens(parts);
        if (w < 16 || w > 4096 || h < 16 || h > 4096)
            throw new java.io.IOException("cabecalho invalido " + w + "x" + h);
        rxVideoW = w; rxVideoH = h;
        final int iw = w, ih = h;
        handler.post(() -> {
            if (rxSurface != null && rxSurface.getSurfaceTexture() != null)
                rxSurface.getSurfaceTexture().setDefaultBufferSize(iw, ih);
            applyAspectLayout();
        });
        rxState = 1;
        rxLastActivityMs = System.currentTimeMillis();
        Net.diag("cabecalho ok " + w + "x" + h + (hdrFps > 0 ? " fpsAlvo=" + hdrFps : "")
                + " via " + transport
                + (skipped > 0 ? " (ressincronizou pulando " + skipped + " bytes)" : ""));

        final long[] lastEcho = {0};
        long surfWait = System.currentTimeMillis();
        while (rxSurf == null && receiving && gen == rxGeneration
                && System.currentTimeMillis() - surfWait < 5000) Thread.sleep(50);
        if (rxSurf == null) throw new java.io.IOException(
                "sem superficie pra decodificar apos 5s (tela do receptor destruida?)");
        if (System.currentTimeMillis() - surfWait > 200)
            Net.diag("esperou " + (System.currentTimeMillis() - surfWait) + "ms pela superficie");
        decoder = createDecoder(w, h, hdrFps);
        currentDecoder = decoder;
        rxFrames = 0; rxBytes = 0; rxDropped = 0; rxRendered = 0; rxRenderDropped = 0;
        byte[] csd = null;
        byte[] dataBuf = new byte[262144];
        boolean firstFrame = true;
        boolean waitingKey = false;
        long resyncs = 0;
        try {
            while (receiving && gen == rxGeneration) {
                if (rxSurf == null) throw new java.io.IOException("superficie do receptor destruida no meio da sessao");
                // Marca NXF1 em cada quadro: perdeu a sincronia, varre
                // ate a proxima marca e volta em um quadro, descartando
                // nao-chave ate o proximo quadro-chave/config.
                int fmagic = 0; long skippedF = 0;
                while (fmagic != SenderService.FRAME_MAGIC) {
                    int bb = in.read();
                    if (bb < 0) throw new java.io.EOFException(
                            "fluxo fechou procurando marca de quadro");
                    fmagic = (fmagic << 8) | bb;
                    if (fmagic != SenderService.FRAME_MAGIC) skippedF++;
                }
                if (skippedF > 4) {
                    resyncs++; waitingKey = true;
                    Net.diag("ressincronizou na marca do quadro pulando "
                            + skippedF + " bytes (ressincronias=" + resyncs
                            + "); esperando quadro-chave");
                    writer.sendByte('R');
                }
                int len = in.readInt();
                long ptsUs = in.readLong();
                int flags = in.readByte();
                long ping = in.readLong();
                long pingReq = in.readLong();
                if (len < 0 || len > 8000000 || flags < 0 || flags > 63) {
                    // Marca falsa dentro dos dados: volta a procurar.
                    Net.diag("quadro invalido len=" + len + " flags=" + flags
                            + "; procurando proxima marca");
                    waitingKey = true;
                    continue;
                }
                if (ping >= 0) rxPingMs = ping;
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastEcho[0] >= 300) {
                    lastEcho[0] = nowMs;
                    java.nio.ByteBuffer echo = java.nio.ByteBuffer.allocate(9);
                    echo.put((byte) 'P'); echo.putLong(pingReq);
                    writer.send(echo.array());
                }
                if (dataBuf.length < len) dataBuf = new byte[len];
                in.readFully(dataBuf, 0, len);
                if (rxState != 1) { // watchdog declarou queda mas os dados voltaram
                    rxState = 1;
                    Net.diag("receptor: dados voltaram apos watchdog; sessao viva de novo");
                }
                byte[] data = dataBuf;
                rxBytes += len + SenderService.FRAME_HEADER_SIZE;
                if ((flags & 4) != 0) continue; // keepalive, tela parada
                if ((flags & 8) != 0) { // cabecalho de sessao / resolucao dinamica
                    String hdrTxt = new String(data, 0, len, "UTF-8");
                    parseSessionTokens(hdrTxt.trim().split(" "));
                    // So registra quando nao e so o token de bateria de 5s
                    if (!hdrTxt.contains("bat=") || hdrTxt.length() < 24)
                        Net.diag("cabecalho de sessao recebido: " + hdrTxt);
                    try {
                        String[] hp = hdrTxt.trim().split(" ");
                        int nw = Integer.parseInt(hp[0]), nh = Integer.parseInt(hp[1]);
                        int nfps = hp.length >= 3 ? Integer.parseInt(hp[2]) : hdrFps;
                        if ((nw != w || nh != h) && nw >= 16 && nw <= 4096 && nh >= 16 && nh <= 4096) {
                            Net.diag("resolucao dinamica no receptor: " + w + "x" + h
                                    + " -> " + nw + "x" + nh + "; recriando decoder");
                            w = nw; h = nh; rxVideoW = w; rxVideoH = h;
                            final int fw = w, fh = h;
                            handler.post(() -> {
                                if (rxSurface != null && rxSurface.getSurfaceTexture() != null)
                                    rxSurface.getSurfaceTexture().setDefaultBufferSize(fw, fh);
                                applyAspectLayout();
                            });
                            java.util.concurrent.CountDownLatch latch =
                                    releaseDecoderAsync(decoder, "resolucao-dinamica");
                            decoder = null;
                            try {
                                if (!latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS))
                                    throw new java.io.IOException(
                                            "decoder antigo nao liberou em 1,5s na troca de resolucao");
                            } catch (InterruptedException e) {
                                throw new java.io.IOException("troca de resolucao interrompida");
                            }
                            decoder = createDecoder(w, h, nfps);
                            currentDecoder = decoder;
                            csd = null; waitingKey = true;
                        }
                    } catch (Exception e) {
                        Net.diag("cabecalho de sessao invalido: " + e);
                    }
                    continue;
                }
                if ((flags & 32) != 0) { audioPlayer.offerConfig(data, len); continue; }
                if ((flags & 16) != 0) { audioPlayer.offerData(data, len); continue; }
                boolean isConfig = (flags & 2) != 0;
                if (isConfig) { csd = java.util.Arrays.copyOf(data, len); Net.diag("config SPS/PPS recebido (" + len + " bytes)"); continue; }
                if (waitingKey && (flags & 1) == 0) { rxDropped++; continue; }
                if ((flags & 1) != 0) waitingKey = false;
                if (firstFrame) {
                    firstFrame = false;
                    Net.diag("primeiro quadro recebido (" + len + " bytes, chave="
                            + ((flags & 1) != 0) + ", csd=" + (csd != null) + ")");
                }
                drainDecoder(decoder); // libera saidas antes de enfileirar
                // Sem buffer: se o decoder esta atrasado, descarta quadros
                // nao-chave velhos em vez de enfileirar.
                int idx = decoder.dequeueInputBuffer(0);
                if (idx < 0) {
                    idx = decoder.dequeueInputBuffer(3000);
                    if (idx < 0) { if ((flags & 1) == 0) { rxDropped++; drainDecoder(decoder); continue; }
                        else { drainDecoder(decoder); idx = decoder.dequeueInputBuffer(30000); if (idx < 0) continue; } }
                }
                ByteBuffer buf = decoder.getInputBuffer(idx);
                buf.clear();
                int total = len + (csd != null && (flags & 1) != 0 ? csd.length : 0);
                if (total > buf.capacity()) { decoder.queueInputBuffer(idx, 0, 0, ptsUs, 0); continue; }
                if (csd != null && (flags & 1) != 0) buf.put(csd);
                buf.put(data, 0, len);
                decoder.queueInputBuffer(idx, 0, total, ptsUs, 0);
                rxFrames++;
                drainDecoder(decoder);
            }
            Net.diag("sessao encerrada: receiving=false apos " + rxFrames + " quadros");
        } finally {
            // Decoder para fora desta thread: se o stop travar, a
            // reconexao nao fica refem (rxBusy libera no chamador).
            if (decoder != null) releaseDecoderAsync(decoder, "fim-sessao");
        }
        } finally {
            if (currentWriter == writer) currentWriter = null;
            audioPlayer.close();
            timed.close();
            writer.close();
        }
    }

    private void drainDecoder(MediaCodec decoder) {
        // So o quadro mais novo vai pra tela: exibir a fila inteira de
        // quadros velhos e lag acumulado no tablet fraco.
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int newest = -1, idx, guard = 0;
        try {
            while (guard++ < 64 && (idx = decoder.dequeueOutputBuffer(info, 0)) >= 0) {
                if (newest >= 0) { decoder.releaseOutputBuffer(newest, false); rxRenderDropped++; }
                newest = idx;
            }
            if (newest >= 0) { decoder.releaseOutputBuffer(newest, true); rxRendered++; }
        } catch (RuntimeException e) {
            // Codec parado/liberado em paralelo (queda/parada): nao e
            // motivo pra derrubar a thread da sessao nem a tela.
            Net.diag("drainDecoder ignorou codec encerrado: " + e.getClass().getSimpleName());
        }
    }

    @Override protected void onDestroy() {
        if (receiving) stopReceiving();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (receiving) stopReceiving();
        else super.onBackPressed();
    }
}
