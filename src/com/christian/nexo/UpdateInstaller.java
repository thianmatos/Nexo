package com.christian.nexo;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;

// Instalacao direta pelo PackageInstaller. O caminho antigo
// (ACTION_VIEW num content:// do provider proprio) podia abrir e
// fechar em silencio no Android/Samsung, sem erro nenhum na tela:
// a atualizacao "carregava e nada acontecia". Aqui o sistema
// devolve o resultado: confirmacao, cancelamento ou o motivo da
// falha, e o APK baixado continua guardado para tentar de novo.
public final class UpdateInstaller {
    private UpdateInstaller() {}

    // Anti-loop: uma instalacao por vez, e nunca outra tentativa a
    // menos de 60s da anterior (timestamp salvo, vale mesmo se o
    // processo morrer no meio). Cada tentativa cria uma sessao do
    // PackageInstaller com uma copia do APK; repeticoes sem trava
    // acumulam copias e enchem o aparelho.
    private static final Object LOCK = new Object();
    private static boolean installing = false;
    private static final long MIN_INTERVAL_MS = 60000;

    static void abandonOwnSessions(Context ctx) {
        try {
            PackageInstaller pi = ctx.getApplicationContext()
                    .getPackageManager().getPackageInstaller();
            for (PackageInstaller.SessionInfo si : pi.getMySessions())
                pi.abandonSession(si.getSessionId());
        } catch (Exception ignored) {}
    }

    static void clearInstalling() {
        synchronized (LOCK) { installing = false; }
    }

    private static void toast(final Context app, final String msg) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    public static void install(final Context ctx, final File apk) {
        final Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            long last = app.getSharedPreferences("nexo", Context.MODE_PRIVATE)
                    .getLong("update_install_last_attempt", 0);
            if (now - last < MIN_INTERVAL_MS) {
                toast(app, "A instalação já foi iniciada agora há pouco. "
                        + "Aguarde um minuto antes de tentar de novo.");
                return;
            }
            installing = true;
            app.getSharedPreferences("nexo", Context.MODE_PRIVATE).edit()
                    .putLong("update_install_last_attempt", now).apply();
        }
        new Thread(new Runnable() {
            @Override public void run() {
                PackageInstaller.Session session = null;
                try {
                    if (apk == null || !apk.exists() || apk.length() == 0)
                        throw new Exception("arquivo da atualização não encontrado");
                    PackageInstaller pi = app.getPackageManager().getPackageInstaller();
                    // Limpa sessoes velhas nossas abandonadas.
                    abandonOwnSessions(app);
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppPackageName(app.getPackageName());
                    params.setSize(apk.length());
                    int id = pi.createSession(params);
                    session = pi.openSession(id);
                    OutputStream out = session.openWrite("update.apk", 0, apk.length());
                    FileInputStream in = new FileInputStream(apk);
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    in.close();
                    session.fsync(out);
                    out.close();
                    Intent intent = new Intent(app, UpdateInstallReceiver.class);
                    intent.setAction(app.getPackageName() + ".UPDATE_INSTALL_RESULT");
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                    PendingIntent pending = PendingIntent.getBroadcast(app, id, intent, flags);
                    session.commit(pending.getIntentSender());
                } catch (final Exception e) {
                    try { if (session != null) session.abandon(); } catch (Exception ignored) {}
                    abandonOwnSessions(app);
                    fail(app, "Não foi possível iniciar a instalação (" + e.getMessage()
                            + "). A atualização continua baixada: toque em Instalar atualização pra tentar de novo.");
                }
            }
        }, "update-install").start();
    }

    static void fail(Context ctx, String msg) {
        clearInstalling();
        abandonOwnSessions(ctx);
        try {
            ctx.getSharedPreferences("nexo", Context.MODE_PRIVATE).edit()
                    .putString("update_install_error", msg).apply();
        } catch (Exception ignored) {}
        final Context app = ctx.getApplicationContext();
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show();
            }
        });
    }
}

class UpdateInstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { ctx.startActivity(confirm); return; }
                catch (Exception ignored) {}
            }
            UpdateInstaller.fail(ctx, "O Android não abriu a confirmação de instalação. "
                    + "A atualização continua baixada: toque em Instalar atualização pra tentar de novo.");
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            UpdateInstaller.clearInstalling();
            ctx.getSharedPreferences("nexo", Context.MODE_PRIVATE).edit()
                    .remove("update_pending_version").remove("update_pending_name")
                    .remove("update_pending_url").remove("update_install_error").apply();
            return;
        }
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String msg = status == PackageInstaller.STATUS_FAILURE_ABORTED
                ? "Instalação cancelada. A atualização continua baixada: toque em Instalar atualização quando quiser."
                : "Não foi possível instalar a atualização"
                        + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")")
                        + ". Ela continua baixada: toque em Instalar atualização pra tentar de novo.";
        UpdateInstaller.fail(ctx, msg);
    }
}
