package com.christian.nexo;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

/** Toque opcional do receptor no celular (v0.14, desligado por padrao).
 *  So age quando o Christian liga o interruptor no Transmitir E ativa
 *  este servico nas configuracoes de acessibilidade do Android. Sem
 *  isso, nenhum toque e injetado. Recebe coordenadas normalizadas
 *  (0..1) do receptor da sessao atual e desenha o gesto na tela real. */
public class TouchService extends AccessibilityService {
    static volatile TouchService instance = null;

    private GestureDescription.StrokeDescription stroke = null;
    private float lastX = -1, lastY = -1;
    private long strokeStart = 0;

    @Override protected void onServiceConnected() {
        instance = this;
        Net.diag("servico de toque (acessibilidade) conectado");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        stroke = null;
        Net.diag("servico de toque (acessibilidade) desconectado");
        return super.onUnbind(intent);
    }

    /** action: 0=desceu, 1=moveu, 2=subiu, 3=cancelou. x/y em 0..1. */
    synchronized void inject(int action, float nx, float ny) {
        try {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            float x = Math.max(0f, Math.min(1f, nx)) * dm.widthPixels;
            float y = Math.max(0f, Math.min(1f, ny)) * dm.heightPixels;
            long now = System.currentTimeMillis();
            if (action == 0 || stroke == null || now - strokeStart > 10000) {
                // Comeco de gesto: trecho curto inicial, continua nos moves.
                Path p = new Path();
                p.moveTo(x, y);
                p.lineTo(x + 1, y + 1);
                stroke = new GestureDescription.StrokeDescription(p, 0, 60, true);
                strokeStart = now;
                dispatch(stroke);
            } else if (action == 1) {
                if (Math.abs(x - lastX) < 2 && Math.abs(y - lastY) < 2) return;
                Path p = new Path();
                p.moveTo(lastX, lastY);
                p.lineTo(x, y);
                stroke = stroke.continueStroke(p, 0, 50, true);
                dispatch(stroke);
            } else { // subiu ou cancelou: fecha o gesto
                Path p = new Path();
                p.moveTo(lastX < 0 ? x : lastX, lastY < 0 ? y : lastY);
                p.lineTo(x, y);
                stroke = stroke.continueStroke(p, 0, 40, false);
                dispatch(stroke);
                stroke = null;
            }
            lastX = x; lastY = y;
        } catch (Exception e) {
            Net.diag("toque injetado falhou: " + e);
            stroke = null;
        }
    }

    private void dispatch(GestureDescription.StrokeDescription s) {
        GestureDescription g = new GestureDescription.Builder().addStroke(s).build();
        boolean ok = dispatchGesture(g, null, null);
        if (!ok) Net.diag("dispatchGesture recusado pelo sistema");
    }
}
