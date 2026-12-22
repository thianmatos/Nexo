package com.christian.nexo;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

// Aviso de fim de atualizacao: "Atualizacao concluida" quando a
// versao nova entra, "Atualizacao mal sucedida" quando o download,
// a conferencia ou a instalacao falham, ou o usuario cancela.
//
// O processo do app pode morrer e ser substituido durante a
// instalacao, entao nada aqui depende de memoria: o estado fica nas
// SharedPreferences "nexo" e tres caminhos conferem o resultado,
// sempre uma vez so (quem avisa limpa as marcas com commit):
//  1. UpdateInstallReceiver recebe STATUS_SUCCESS do PackageInstaller
//     (ja rodando o codigo da versao nova);
//  2. UpdateReplacedReceiver recebe MY_PACKAGE_REPLACED;
//  3. primeira abertura da versao nova (MainActivity.onCreate).
// Na transicao de uma versao antiga (sem estas marcas) para esta, a
// deteccao usa o que a versao antiga ja gravava: update_pending_version
// igual a versao instalada, ou welcomeSeen sem last_seen_version_code.
// Instalacao nova do zero nao avisa nada: so grava a versao vista.
final class UpdateNotify {
    private UpdateNotify() {}

    // Canal versionado: canais sao imutaveis depois de criados, entao
    // o canal antigo "atualizacoes" (IMPORTANCE_DEFAULT, criado pela
    // v0.30) nunca viraria heads-up so mudando o codigo. O id novo
    // nasce com IMPORTANCE_HIGH: o aviso flutua no topo da tela como
    // o do sistema, alem de ficar na cortina de notificacoes.
    // Sem fullScreenIntent: aquilo e para chamada/alarme, exige
    // permissao propria e tomaria a tela toda por um aviso de update.
    private static final String CHANNEL_ID = "atualizacoes_v2";
    private static final String OLD_CHANNEL_ID = "atualizacoes";
    private static final int NOTIF_ID = 3001;
    // Janela anti-duplicado do aviso de falha quando nao ha id de
    // tentativa (ex.: cancelamento vindo de versao antiga).
    private static final long FAILURE_DEDUP_MS = 15000;

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences("nexo", Context.MODE_PRIVATE);
    }

    private static String currentVersionName(Context ctx) {
        try {
            String v = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) { return ""; }
    }

    private static long currentVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return -1; }
    }

    /** Nova tentativa de download: id proprio para o aviso de falha
     *  sair uma vez por tentativa, mesmo com varios callbacks. */
    static void markDownloadStarting(Context ctx, String targetVersion) {
        try {
            prefs(ctx).edit()
                    .putString("update_attempt_id",
                            java.util.UUID.randomUUID().toString())
                    .putString("update_attempt_version",
                            targetVersion == null ? "" : targetVersion)
                    .commit();
        } catch (Exception ignored) {}
    }

    /** Nova tentativa de instalacao (depois da trava anti-loop). */
    static void markInstallStarting(Context ctx) {
        try {
            prefs(ctx).edit()
                    .putString("update_attempt_id",
                            java.util.UUID.randomUUID().toString())
                    .commit();
        } catch (Exception ignored) {}
    }

    /** Antes do commit da sessao do PackageInstaller: grava qual
     *  versao esta entrando, com commit sincrono, para a versao nova
     *  reconhecer a propria chegada mesmo se este processo morrer. */
    static void markInstallTarget(Context ctx, java.io.File apk) {
        try {
            PackageInfo cand = ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (cand == null) return;
            long code = Build.VERSION.SDK_INT >= 28
                    ? cand.getLongVersionCode() : cand.versionCode;
            prefs(ctx).edit()
                    .putString("update_done_pending_version",
                            cand.versionName == null ? "" : cand.versionName)
                    .putLong("update_done_pending_code", code)
                    .putString("update_attempt_version",
                            cand.versionName == null ? "" : cand.versionName)
                    .commit();
        } catch (Exception ignored) {}
    }

    static void onInstallSuccess(Context ctx) { reconcile(ctx); }
    static void onPackageReplaced(Context ctx) { reconcile(ctx); }
    static void checkOnLaunch(Context ctx) { reconcile(ctx); }

    /** Se o aviso de sucesso ficou esperando a permissao de
     *  notificacao, posta agora que ela foi concedida; se foi
     *  negada, desiste para nao avisar tarde demais. */
    static void onNotificationPermissionResult(Context ctx, boolean granted) {
        try {
            SharedPreferences p = prefs(ctx);
            String waiting = p.getString("update_done_unnotified_version", "");
            if (waiting.isEmpty()) return;
            p.edit().remove("update_done_unnotified_version").commit();
            if (granted && waiting.equals(currentVersionName(ctx)))
                post(ctx, "Atualização concluída",
                        "Nexo atualizado para a versão " + waiting
                                + ". Toque para abrir.");
        } catch (Exception ignored) {}
    }

    private static synchronized void reconcile(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            SharedPreferences p = prefs(app);
            String curName = currentVersionName(app);
            long curCode = currentVersionCode(app);
            if (curName.isEmpty() || curCode <= 0) return;

            String donePending = p.getString("update_done_pending_version", "");
            long donePendingCode = p.getLong("update_done_pending_code", -1);
            String downloadedPending = p.getString("update_pending_version", "");
            String unnotified = p.getString("update_done_unnotified_version", "");
            long lastSeen = p.getLong("last_seen_version_code", -1);

            boolean doneMatches = curName.equals(donePending)
                    || donePendingCode == curCode;
            boolean downloadedMatches = curName.equals(downloadedPending);
            boolean unnotifiedMatches = curName.equals(unnotified);
            boolean versionIncreased = lastSeen > 0 && curCode > lastSeen;
            // Versao antiga (antes destas marcas) ja usada neste
            // aparelho: welcomeSeen gravado e nenhuma versao vista.
            boolean legacyUpgrade = lastSeen <= 0
                    && p.getBoolean("welcomeSeen", false);

            boolean updated = doneMatches || downloadedMatches
                    || unnotifiedMatches || versionIncreased || legacyUpgrade;

            SharedPreferences.Editor e = p.edit();
            e.putLong("last_seen_version_code", curCode);
            if (doneMatches) {
                e.remove("update_done_pending_version");
                e.remove("update_done_pending_code");
            }
            if (downloadedMatches) {
                // O APK pendente era justamente esta versao: limpa o
                // pendente (o arquivo sai na limpeza da abertura).
                // Pendente de versao futura nao e tocado.
                e.remove("update_pending_version");
                e.remove("update_pending_name");
                e.remove("update_pending_url");
                e.remove("update_install_error");
            }
            if (!updated) {
                e.commit();
                return;
            }
            e.remove("update_attempt_id");
            if (canNotify(app)) {
                e.remove("update_done_unnotified_version");
                e.commit();
                post(app, "Atualização concluída",
                        "Nexo atualizado para a versão " + curName
                                + ". Toque para abrir.");
            } else {
                // Sem permissao de notificacao: guarda para a
                // primeira abertura tentar de novo (a abertura pede
                // a permissao e o resultado chama
                // onNotificationPermissionResult).
                e.putString("update_done_unnotified_version", curName);
                e.commit();
            }
        } catch (Exception ignored) {}
    }

    /** Falha ou cancelamento: avisa uma vez por tentativa, limpa a
     *  marca de sucesso pendente (nunca avisar "concluida" depois de
     *  falhar) e mantem update_pending_* intacto para tentar de
     *  novo pelo botao, como ja era. */
    static synchronized void notifyFailure(Context ctx, boolean cancelled) {
        try {
            Context app = ctx.getApplicationContext();
            SharedPreferences p = prefs(app);
            String attempt = p.getString("update_attempt_id", "");
            String notifiedAttempt =
                    p.getString("update_failure_notified_attempt", "");
            long now = System.currentTimeMillis();
            long lastAt = p.getLong("update_failure_notified_at", 0);
            if (!attempt.isEmpty() && attempt.equals(notifiedAttempt)) return;
            if (attempt.isEmpty() && now - lastAt < FAILURE_DEDUP_MS) return;

            String target = p.getString("update_attempt_version", "");
            if (target.isEmpty())
                target = p.getString("update_done_pending_version", "");
            if (target.isEmpty())
                target = p.getString("update_pending_version", "");

            p.edit()
                    .remove("update_done_pending_version")
                    .remove("update_done_pending_code")
                    .putString("update_failure_notified_attempt", attempt)
                    .putLong("update_failure_notified_at", now)
                    .commit();

            String text;
            if (cancelled) {
                text = target.isEmpty()
                        ? "A instalação foi cancelada. Toque para abrir o Nexo e tentar de novo quando quiser."
                        : "A instalação da versão " + target + " foi cancelada. Toque para abrir o Nexo e tentar de novo quando quiser.";
            } else {
                text = target.isEmpty()
                        ? "Não foi possível concluir a atualização. Toque para abrir o Nexo e tentar de novo."
                        : "Não foi possível concluir a atualização para a versão " + target + ". Toque para abrir o Nexo e tentar de novo.";
            }
            if (canNotify(app)) post(app, "Atualização mal sucedida", text);
        } catch (Exception ignored) {}
    }

    private static boolean canNotify(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED)
                return false;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm != null && nm.areNotificationsEnabled();
        } catch (Exception e) { return false; }
    }

    private static void post(Context ctx, String title, String text) {
        NotificationManager nm = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        // Remove o canal antigo (importancia padrao) para nao deixar
        // duas entradas "Atualizacoes" nas configuracoes do sistema.
        try { nm.deleteNotificationChannel(OLD_CHANNEL_ID); }
        catch (Exception ignored) {}
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Atualizações",
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Avisos de atualização do Nexo");
        // Heads-up de verdade: importancia alta + som/vibracao no
        // canal. So importancia alta sem som pode nao flutuar em
        // alguns aparelhos. O usuario continua podendo baixar o
        // nivel ou silenciar o canal nas configuracoes; nesse caso
        // o Android nao flutua e nao ha como o app forcar.
        Uri sound = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_NOTIFICATION);
        if (sound != null) {
            channel.setSound(sound, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
        }
        channel.enableVibration(true);
        channel.setVibrationPattern(new long[]{0, 200, 100, 200});
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        channel.setShowBadge(true);
        nm.createNotificationChannel(channel);

        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(ctx, NOTIF_ID, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .setPriority(Notification.PRIORITY_HIGH)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .build();
        nm.notify(NOTIF_ID, n);
    }
}
