package com.christian.nexo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

// PRECISA ser public e ficar em arquivo proprio, igual ao
// UpdateInstallReceiver: o Android instancia receiver do manifesto
// por reflexao. Recebe MY_PACKAGE_REPLACED quando uma versao nova
// do Nexo termina de instalar por cima desta, mesmo sem o usuario
// abrir o app, e avisa "Atualizacao concluida" uma vez so.
public class UpdateReplacedReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent != null
                && Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction()))
            UpdateNotify.onPackageReplaced(ctx);
    }
}
