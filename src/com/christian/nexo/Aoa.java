package com.christian.nexo;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

/** Android Open Accessory (AOA): o tablet é o host do cabo, o celular
 *  vira "acessório" e os dados vão por bulk transfer, sem rede.
 *  É o caminho certo porque tethering USB foi feito pra PC como host
 *  (driver RNDIS); Android como host não cria interface de rede pro
 *  outro Android, por isso o celular nunca ganhava rndis. */
final class Aoa {
    // Papeis reais medidos em campo (v0.3): o CELULAR e o host do cabo
    // (enxerga o tablet AJ-C58 como dispositivo USB) e o tablet e o lado
    // dispositivo. Logo quem inicia o handshake AOA e o transmissor
    // (celular/host), colocando o tablet em modo acessorio; o receptor
    // (tablet) espera o acessorio aparecer e abre os fluxos dele.
    static final String ACTION_USB_PERMISSION = "com.christian.nexo.USB_PERMISSION";
    static final int GOOGLE_VID = 0x18D1;

    static UsbManager manager(Context c) {
        return (UsbManager) c.getSystemService(Context.USB_SERVICE);
    }

    static String describe(Context c) {
        StringBuilder sb = new StringBuilder();
        PackageManager pm = c.getPackageManager();
        sb.append("USB host: ").append(pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST))
          .append(" · acessório: ").append(pm.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY));
        try {
            UsbManager um = manager(c);
            Map<String, UsbDevice> devs = um.getDeviceList();
            sb.append("\ndispositivos USB (host): ").append(devs.size());
            for (UsbDevice d : devs.values()) {
                sb.append("\n  ").append(d.getDeviceName())
                  .append(" vid=").append(String.format("%04x", d.getVendorId()))
                  .append(" pid=").append(String.format("%04x", d.getProductId()))
                  .append(" ").append(d.getManufacturerName())
                  .append(" / ").append(d.getProductName())
                  .append(" perm=").append(um.hasPermission(d));
            }
            UsbAccessory[] accs = um.getAccessoryList();
            sb.append("\nacessórios AOA: ").append(accs == null ? 0 : accs.length);
            if (accs != null) for (UsbAccessory a : accs) {
                sb.append("\n  ").append(a.getManufacturer()).append(" / ")
                  .append(a.getModel()).append(" perm=").append(um.hasPermission(a));
            }
        } catch (Exception e) {
            sb.append("\nerro USB: ").append(e.getMessage());
        }
        return sb.toString();
    }

    static boolean isAccessoryDevice(UsbDevice d) {
        return d.getVendorId() == GOOGLE_VID
                && d.getProductId() >= 0x2D00 && d.getProductId() <= 0x2D05;
    }

    /** Lado celular/transmissor (host): procura o tablet, pede permissao,
     *  faz o handshake AOA (51/52/53) colocando o tablet em modo
     *  acessorio, espera ele re-enumerar (Google 18d1:2d00/2d01) e abre
     *  os endpoints bulk pra escrever o video.
     *  Retorna null se parar, estourar o prazo ou nao achar nada. */
    static Streams hostConnect(Context c, java.util.function.BooleanSupplier keepGoing,
                               long timeoutMs) throws Exception {
        UsbManager um = manager(c);
        long deadline = System.currentTimeMillis() + timeoutMs;
        long lastPermReq = 0;
        int lastPermId = 0;
        int handshakeId = 0;
        long handshakeAt = 0;
        java.util.Map<Integer, Long> protoFailAt = new java.util.HashMap<>();
        while (keepGoing.getAsBoolean() && System.currentTimeMillis() < deadline) {
            java.util.List<UsbDevice> devs =
                    new java.util.ArrayList<>(um.getDeviceList().values());
            // Ordem: ja em modo acessorio > tablet conhecido/nomeado > resto.
            devs.sort((a, b) -> rank(a) - rank(b));
            if (devs.isEmpty()) { Thread.sleep(700); continue; }
            boolean acted = false;
            for (UsbDevice target : devs) {
                int id = (target.getVendorId() << 16) | target.getProductId();
                if (!um.hasPermission(target)) {
                    long now = System.currentTimeMillis();
                    if (now - lastPermReq > 4000 || id != lastPermId) {
                        lastPermReq = now; lastPermId = id;
                        Net.diag("AOA host pedindo permissao USB p/ "
                                + target.getManufacturerName() + " / " + target.getProductName()
                                + " vid=" + String.format("%04x", target.getVendorId())
                                + " pid=" + String.format("%04x", target.getProductId()));
                        PendingIntent pi = PendingIntent.getBroadcast(c, 0,
                                new Intent(ACTION_USB_PERMISSION).setPackage(c.getPackageName()),
                                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                        um.requestPermission(target, pi);
                    }
                    acted = true;
                    break; // espera a resposta antes de mexer em outro
                }
                if (isAccessoryDevice(target)) {
                    Net.diag("AOA tablet ja em modo acessorio, abrindo bulk");
                    return openBulk(um, target);
                }
                Long failAt = protoFailAt.get(id);
                if (failAt != null && System.currentTimeMillis() - failAt < 8000) continue;
                if (id == handshakeId && System.currentTimeMillis() - handshakeAt < 10000) {
                    acted = true; // handshake enviado, esperando re-enumerar
                    continue;
                }
                UsbDeviceConnection conn = um.openDevice(target);
                if (conn == null) {
                    Net.diag("AOA openDevice falhou vid="
                            + String.format("%04x", target.getVendorId()));
                    protoFailAt.put(id, System.currentTimeMillis());
                    continue;
                }
                try {
                    byte[] buf = new byte[2];
                    int r = conn.controlTransfer(0xC0, 51, 0, 0, buf, 2, 2000);
                    int proto = r == 2 ? (buf[0] & 0xFF) | ((buf[1] & 0xFF) << 8) : 0;
                    Net.diag("AOA getProtocol " + target.getProductName()
                            + " r=" + r + " proto=" + proto);
                    if (proto < 1) {
                        protoFailAt.put(id, System.currentTimeMillis());
                        continue;
                    }
                    String[] strings = {"thianmatos", "Nexo", "Espelhamento pelo cabo",
                            "0.16", "https://github.com/thianmatos", "nexo1"};
                    for (int i = 0; i < strings.length; i++) {
                        byte[] str = (strings[i] + "\0").getBytes("UTF-8");
                        int sr = conn.controlTransfer(0x40, 52, 0, i, str, str.length, 2000);
                        Net.diag("AOA string " + i + " r=" + sr);
                    }
                    int sr = conn.controlTransfer(0x40, 53, 0, 0, null, 0, 2000);
                    Net.diag("AOA startAccessory r=" + sr
                            + "; tablet vai re-enumerar como acessorio");
                    handshakeId = id;
                    handshakeAt = System.currentTimeMillis();
                    acted = true;
                } finally {
                    try { conn.close(); } catch (Exception ignored) {}
                }
                break;
            }
            Thread.sleep(acted ? 800 : 700);
        }
        Net.diag("AOA host: prazo esgotado sem conectar pelo cabo");
        return null;
    }

    private static int rank(UsbDevice d) {
        if (isAccessoryDevice(d)) return 0;
        String name = ((d.getManufacturerName() == null ? "" : d.getManufacturerName())
                + " " + (d.getProductName() == null ? "" : d.getProductName())).toLowerCase();
        if (d.getVendorId() == 0x0e8d || name.contains("aj-c58")
                || name.contains("mediatek") || name.contains("tablet")) return 1;
        if (d.getProductName() != null) return 2;
        return 3;
    }

    /** Lado tablet/receptor (acessorio): espera o celular (host) colocar
     *  este aparelho em modo acessorio, pede permissao se preciso e abre
     *  os fluxos do acessorio pra ler o video. */
    static Streams accessoryConnect(Context c,
                                    java.util.function.BooleanSupplier keepGoing)
            throws Exception {
        UsbManager um = manager(c);
        long lastPermReq = 0;
        while (keepGoing.getAsBoolean()) {
            UsbAccessory[] accs = um.getAccessoryList();
            if (accs == null || accs.length == 0) { Thread.sleep(700); continue; }
            UsbAccessory acc = accs[0];
            if (!um.hasPermission(acc)) {
                long now = System.currentTimeMillis();
                if (now - lastPermReq > 4000) {
                    lastPermReq = now;
                    Net.diag("AOA acessorio pedindo permissao: "
                            + acc.getManufacturer() + " / " + acc.getModel());
                    PendingIntent pi = PendingIntent.getBroadcast(c, 0,
                            new Intent(ACTION_USB_PERMISSION).setPackage(c.getPackageName()),
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    um.requestPermission(acc, pi);
                }
                Thread.sleep(700);
                continue;
            }
            android.os.ParcelFileDescriptor fd = um.openAccessory(acc);
            if (fd == null) {
                Net.diag("AOA openAccessory falhou; tentando de novo");
                Thread.sleep(1500);
                continue;
            }
            Net.diag("AOA acessorio aberto: " + acc.getManufacturer()
                    + " / " + acc.getModel() + " v" + acc.getVersion());
            // Leitura do acessorio em pedacos de 512 bytes (um pacote
            // bulk): pedir 16K de uma vez ao fd do gadget MediaTek
            // devolveu "Invalid argument" aos 41s na v0.5 e derrubou
            // o receptor primeiro. Pacote a pacote, igual a escrita.
            return new Streams(new ChunkedInput(new FileInputStream(fd.getFileDescriptor()), 512),
                    new FileOutputStream(fd.getFileDescriptor()),
                    () -> { try { fd.close(); } catch (Exception ignored) {} });
        }
        return null;
    }

    private static Streams openBulk(UsbManager um, UsbDevice d) throws Exception {
        UsbDeviceConnection conn = um.openDevice(d);
        if (conn == null) throw new IOException("openDevice acessório falhou");
        UsbInterface intf = null;
        UsbEndpoint epIn = null, epOut = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface cand = d.getInterface(i);
            UsbEndpoint in = null, out = null;
            for (int j = 0; j < cand.getEndpointCount(); j++) {
                UsbEndpoint ep = cand.getEndpoint(j);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) in = ep; else out = ep;
            }
            if (in != null && out != null) { intf = cand; epIn = in; epOut = out; break; }
        }
        if (intf == null) throw new IOException("sem endpoints bulk no acessório");
        if (!conn.claimInterface(intf, true)) throw new IOException("claimInterface falhou");
        Net.diag("AOA bulk aberto epIn=" + epIn.getAddress() + " epOut=" + epOut.getAddress()
                + " maxPacketIn=" + epIn.getMaxPacketSize()
                + " maxPacketOut=" + epOut.getMaxPacketSize());
        final UsbInterface claimed = intf;
        final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        return new Streams(new BulkInput(conn, epIn, closed),
                new BulkOutput(conn, epOut, closed), () -> {
            closed.set(true);
            try { conn.releaseInterface(claimed); } catch (Exception ignored) {}
            try { conn.close(); } catch (Exception ignored) {}
        });
    }

    /** Limita cada read() do fluxo de baixo a maxChunk bytes, mesmo
     *  se quem chama (BufferedInputStream/readFully) pedir 16K+. */
    private static final class ChunkedInput extends InputStream {
        private final InputStream in; private final int maxChunk;
        ChunkedInput(InputStream in, int maxChunk) { this.in = in; this.maxChunk = maxChunk; }
        @Override public int read() throws IOException { return in.read(); }
        @Override public int read(byte[] b, int off, int count) throws IOException {
            return in.read(b, off, Math.min(count, maxChunk));
        }
        @Override public void close() throws IOException { in.close(); }
    }

    static final class Streams {
        final InputStream in; final OutputStream out; final Runnable closer;
        Streams(InputStream in, OutputStream out, Runnable closer) {
            this.in = in; this.out = out; this.closer = closer;
        }
        void close() { try { closer.run(); } catch (Exception ignored) {} }
    }

    private static final class BulkInput extends InputStream {
        private final UsbDeviceConnection conn; private final UsbEndpoint ep;
        private final java.util.concurrent.atomic.AtomicBoolean closed;
        private final byte[] buf;
        private int pos = 0, len = 0;
        BulkInput(UsbDeviceConnection c, UsbEndpoint e,
                  java.util.concurrent.atomic.AtomicBoolean closed) {
            conn = c; ep = e; this.closed = closed;
            // Pedir mais que o maxPacketSize do endpoint faz o
            // bulkTransfer falhar/truncar em varios aparelhos (v0.4
            // pedia 64K num endpoint de 512). Um pacote por vez.
            int mp = e.getMaxPacketSize();
            buf = new byte[mp > 0 ? mp : 512];
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int r = read(one, 0, 1);
            return r < 0 ? -1 : one[0] & 0xFF;
        }
        @Override public int read(byte[] b, int off, int count) throws IOException {
            if (pos >= len) {
                int fails = 0;
                while (true) {
                    if (closed.get()) throw new IOException("bulk read: canal fechado");
                    int r = conn.bulkTransfer(ep, buf, buf.length, 1000);
                    if (r > 0) { pos = 0; len = r; break; }
                    // r<0 aqui e quase sempre timeout esperando o eco de
                    // ping (1x/s); nao e queda. So desiste se fechar.
                    if (++fails == 5) Net.diag("bulk read: 5 timeouts seguidos"
                            + " (esperando eco; cabo ainda aberto)");
                    try { Thread.sleep(150); } catch (InterruptedException ie) {
                        throw new IOException("bulk read interrompido");
                    }
                }
            }
            int n = Math.min(count, len - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    private static final class BulkOutput extends OutputStream {
        private final UsbDeviceConnection conn; private final UsbEndpoint ep;
        private final java.util.concurrent.atomic.AtomicBoolean closed;
        private final int chunkSize;
        BulkOutput(UsbDeviceConnection c, UsbEndpoint e,
                   java.util.concurrent.atomic.AtomicBoolean closed) {
            conn = c; ep = e; this.closed = closed;
            // CAUSA PROVAVEL DA QUEDA v0.4: escrever 16K de uma vez num
            // endpoint bulk de 512 bytes. Em varios hosts o
            // bulkTransfer retorna -1 na primeira escrita grande e a
            // transmissao morria logo apos conectar. Agora vai pacote
            // a pacote, no tamanho que o endpoint anuncia.
            int mp = e.getMaxPacketSize();
            chunkSize = mp > 0 ? mp : 512;
        }
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int count) throws IOException {
            int sent = 0;
            int zeroRetries = 0;
            while (sent < count) {
                if (closed.get()) throw new IOException("bulk write: canal fechado");
                int chunk = Math.min(chunkSize, count - sent);
                // Sem copyOfRange: 143MB/512B eram ~280 mil alocacoes
                // numa sessao de 5min. Offset direto no mesmo array.
                int r = conn.bulkTransfer(ep, b, off + sent, chunk, 5000);
                if (r < 0) throw new IOException("bulk write falhou apos " + sent
                        + "/" + count + " bytes (chunk=" + chunk
                        + " maxPacket=" + chunkSize + "; cabo removido ou receptor parado?)");
                if (r == 0) {
                    if (++zeroRetries > 20) throw new IOException(
                            "bulk write sem progresso apos " + sent + "/" + count + " bytes");
                    try { Thread.sleep(50); } catch (InterruptedException ie) {
                        throw new IOException("bulk write interrompido");
                    }
                    continue;
                }
                zeroRetries = 0;
                sent += r;
            }
        }
    }
}
