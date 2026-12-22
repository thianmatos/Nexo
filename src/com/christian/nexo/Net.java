package com.christian.nexo;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Interfaces de rede do aparelho, com preferência pelo cabo USB
 *  (tethering = rndis/usb/ncm/ecm). A v0.1 aceitava a primeira resposta
 *  da descoberta, que vinha pelo Wi-Fi, e nunca tentava o cabo. */
final class Net {
    static final class Iface {
        String name; String ip; int prefix; InetAddress broadcast;
        boolean usb; boolean wifi;
    }

    static volatile String lastDiag = "";
    private static java.io.File diagFile = null;
    // v0.12: diag() nunca faz IO na thread de quem chama (a main
    // chamava a cada segundo e o arquivo pode demorar no tablet
    // fraco). Fila + uma thread escritora; ordem preservada.
    private static final java.util.concurrent.LinkedBlockingQueue<Object> diagQueue =
            new java.util.concurrent.LinkedBlockingQueue<>(2000);
    private static volatile boolean diagWriterStarted = false;

    /** Diagnostico em arquivo: se o sistema matar o processo (OOM,
     *  bateria), o registro em memoria some junto. Em arquivo, o
     *  Copiar diagnostico da proxima abertura mostra onde parou. */
    static synchronized void initDiag(android.content.Context c) {
        try {
            if (diagFile == null) {
                diagFile = new java.io.File(c.getFilesDir(), "nexo-diag.txt");
                if (diagFile.exists() && diagFile.length() > 65536) diagFile.delete();
                startDiagWriter();
                final Thread.UncaughtExceptionHandler prev =
                        Thread.getDefaultUncaughtExceptionHandler();
                Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                    diag("CRASH nao tratado em " + t.getName() + ": " + e);
                    flushDiag(400);
                    // Encadeia pro handler do sistema: engolir o crash
                    // deixava o processo zumbi com a tela congelada
                    // (app "travado todo" depois da queda). Morrer e
                    // reabrir limpo e melhor que congelar.
                    if (prev != null) prev.uncaughtException(t, e);
                    else { android.os.Process.killProcess(android.os.Process.myPid());
                           System.exit(10); }
                });
            }
        } catch (Exception ignored) {}
    }

    private static void startDiagWriter() {
        if (diagWriterStarted) return;
        diagWriterStarted = true;
        Thread w = new Thread(() -> {
            while (true) {
                try {
                    Object item = diagQueue.take();
                    if (item instanceof java.util.concurrent.CountDownLatch) {
                        ((java.util.concurrent.CountDownLatch) item).countDown();
                        continue;
                    }
                    if (diagFile != null) {
                        java.io.FileWriter fw = new java.io.FileWriter(diagFile, true);
                        fw.write((String) item); fw.close();
                    }
                } catch (Exception ignored) {}
            }
        }, "nexo-diag-writer");
        w.setDaemon(true);
        w.start();
    }

    static void flushDiag(long timeoutMs) {
        if (!diagWriterStarted) return;
        java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        if (diagQueue.offer(latch)) {
            try { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) {}
        }
    }

    static String diagTail() {
        flushDiag(300);
        try {
            if (diagFile != null && diagFile.exists()) {
                byte[] all = java.nio.file.Files.readAllBytes(diagFile.toPath());
                String txt = new String(all, "UTF-8");
                return txt.length() > 6000 ? txt.substring(txt.length() - 6000) : txt;
            }
        } catch (Exception ignored) {}
        return lastDiag;
    }

    static void diag(String line) {
        // Horario em cada linha: pra cruzar celular x tablet e ver quem
        // parou primeiro e quanto tempo durou a sessao.
        String ts = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date());
        String entry = ts + " " + line + "\n";
        synchronized (Net.class) {
            String s = lastDiag + entry;
            if (s.length() > 9000) s = s.substring(s.length() - 9000);
            lastDiag = s;
        }
        startDiagWriter();
        if (!diagQueue.offer(entry)) { diagQueue.poll(); diagQueue.offer(entry); }
    }

    static boolean isUsbName(String n) {
        n = n.toLowerCase();
        return n.contains("rndis") || n.contains("usb") || n.contains("ncm")
                || n.contains("ecm") || n.contains("tether");
    }

    static List<Iface> list() {
        List<Iface> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a == null || a.getHostAddress() == null
                            || !a.getHostAddress().contains(".")) continue;
                    Iface f = new Iface();
                    f.name = ni.getName();
                    f.ip = a.getHostAddress();
                    f.prefix = ia.getNetworkPrefixLength();
                    f.broadcast = ia.getBroadcast();
                    f.usb = isUsbName(f.name);
                    f.wifi = f.name.toLowerCase().startsWith("wlan");
                    out.add(f);
                }
            }
        } catch (Exception ignored) {}
        // Cabo primeiro, Wi-Fi depois, resto por último.
        Collections.sort(out, (x, y) -> rank(x) - rank(y));
        return out;
    }

    private static int rank(Iface f) { return f.usb ? 0 : (f.wifi ? 1 : 2); }

    static String tag(Iface f) {
        return f.usb ? "cabo USB" : (f.wifi ? "Wi-Fi" : "outra rede");
    }

    /** Linhas legíveis: "rndis0 (cabo USB): 192.168.42.129" */
    static String describe() {
        List<Iface> l = list();
        if (l.isEmpty()) return "sem rede ainda";
        StringBuilder sb = new StringBuilder();
        for (Iface f : l) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(f.name).append(" (").append(tag(f)).append("): ").append(f.ip);
        }
        return sb.toString();
    }

    /** Payload da descoberta: "rndis0=192.168.42.129;wlan0=192.168.10.41" */
    static String payload() {
        StringBuilder sb = new StringBuilder();
        for (Iface f : list()) {
            if (sb.length() > 0) sb.append(";");
            sb.append(f.name).append("=").append(f.ip);
        }
        return sb.toString();
    }

    static boolean sameSubnet(String ip, Iface f) {
        try {
            long a = toLong(ip), b = toLong(f.ip);
            if (a < 0 || b < 0) return false;
            int p = Math.min(32, Math.max(0, f.prefix));
            long mask = p == 0 ? 0 : (0xFFFFFFFFL << (32 - p)) & 0xFFFFFFFFL;
            return (a & mask) == (b & mask);
        } catch (Exception e) { return false; }
    }

    static long toLong(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return -1;
        long v = 0;
        for (String s : parts) v = (v << 8) | (Long.parseLong(s) & 0xFF);
        return v;
    }

    static String fromLong(long v) {
        return ((v >> 24) & 0xFF) + "." + ((v >> 16) & 0xFF) + "."
                + ((v >> 8) & 0xFF) + "." + (v & 0xFF);
    }

    /** Endereços prováveis do outro lado do cabo (quem faz tethering
     *  costuma ser o .1 ou o .129 da sub-rede). Reserva, se a
     *  descoberta não responder. */
    static List<String> usbGatewayGuesses(List<Iface> mine) {
        List<String> out = new ArrayList<>();
        for (Iface f : mine) {
            if (!f.usb) continue;
            long base = toLong(f.ip);
            int p = Math.min(32, Math.max(0, f.prefix));
            long mask = p == 0 ? 0 : (0xFFFFFFFFL << (32 - p)) & 0xFFFFFFFFL;
            long net = base & mask;
            for (long host : new long[]{1, 129, 2}) {
                String g = fromLong(net | host);
                if (!g.equals(f.ip) && !out.contains(g)) out.add(g);
            }
        }
        return out;
    }
}
