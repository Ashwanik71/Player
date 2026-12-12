package com.brouken.player.wled;

// Adapted from WLED TV's WledUdpSender (leonida92/wled-tv, CC BY-NC 4.0).

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/**
 * Sends realtime frames to WLED over UDP: DDP (port 4048, multi-packet with push flag, RGB or RGBW),
 * DRGB or WARLS (port 21324). One socket and one packet buffer are reused; no allocations per frame.
 */
public final class WledUdpSender implements WledFrameSink {

    public interface ErrorListener {
        void onError(String message);
    }

    static final int MAX_DRGB_LEDS = 490;
    static final int DDP_HEADER_LEN = 10;
    static final int DDP_MAX_CHANNELS_PER_PACKET = 1440;
    private static final int DDP_FLAG_VER1 = 0x40;
    private static final int DDP_FLAG_PUSH = 0x01;
    // DDP data type: TTT = 001 RGB / 011 RGBW, SSS = 011 (8 bits per channel).
    // WLED reads TTT == 011 as 4 channels per LED, anything else as 3.
    private static final int DDP_TYPE_RGB = 0x0B;
    private static final int DDP_TYPE_RGBW = 0x1B;
    private static final int DDP_ID_DEFAULT = 0x01;
    private static final byte REALTIME_TIMEOUT_SECONDS = 2;

    private final ErrorListener errorListener;
    private final Object lock = new Object();
    private DatagramSocket socket;
    private String cachedHost;
    private InetAddress cachedAddress;
    private byte[] buffer = new byte[0];
    private DatagramPacket packet;
    private int ddpSequence;
    private long lastErrorTime;

    public WledUdpSender(ErrorListener errorListener) {
        this.errorListener = errorListener;
    }

    @Override
    public int send(WledSettings s, byte[] wire, int leds) {
        synchronized (lock) {
            String host = s.cleanIp();
            if (host.isEmpty() || leds <= 0) return 0;
            try {
                InetAddress address = resolve(host);
                DatagramSocket sock = ensureSocket();
                switch (s.protocol) {
                    case DRGB:
                        return sendDrgb(sock, address, s.port(), wire, leds);
                    case WARLS:
                        return sendWarls(sock, address, s.port(), wire, leds);
                    case DDP:
                    default:
                        return sendDdp(sock, address, s.port(), wire, leds, s.wireBytesPerLed() == 4);
                }
            } catch (Exception e) {
                report("Sending to " + host + " failed: " + e);
                closeLocked();
                return 0;
            }
        }
    }

    private InetAddress resolve(String host) throws Exception {
        if (cachedAddress != null && host.equals(cachedHost)) return cachedAddress;
        cachedAddress = InetAddress.getByName(host);
        cachedHost = host;
        return cachedAddress;
    }

    private DatagramSocket ensureSocket() throws Exception {
        if (socket == null || socket.isClosed()) {
            socket = new DatagramSocket();
            try {
                // Mark packets as low-latency (DSCP EF), so Wi-Fi sends them in its fastest queue.
                socket.setTrafficClass(0xB8);
            } catch (Exception ignored) {
            }
        }
        return socket;
    }

    private DatagramPacket packetFor(int size, InetAddress address, int port) {
        if (buffer.length < size) {
            buffer = new byte[size];
            packet = null;
        }
        if (packet == null) packet = new DatagramPacket(buffer, buffer.length);
        packet.setAddress(address);
        packet.setPort(port);
        return packet;
    }

    private int sendDdp(DatagramSocket sock, InetAddress address, int port, byte[] wire, int leds,
                        boolean rgbw) throws Exception {
        int total = leds * (rgbw ? 4 : 3);
        if (wire.length < total) return 0;
        int packets = (total - 1) / DDP_MAX_CHANNELS_PER_PACKET + 1;
        ddpSequence = ddpSequence >= 15 ? 1 : ddpSequence + 1;
        DatagramPacket p = packetFor(DDP_HEADER_LEN + Math.min(total, DDP_MAX_CHANNELS_PER_PACKET), address, port);
        byte[] buf = buffer;
        int offset = 0, remaining = total, sent = 0;
        for (int i = 0; i < packets; i++) {
            boolean last = i == packets - 1;
            int chunk = Math.min(remaining, DDP_MAX_CHANNELS_PER_PACKET);
            buf[0] = (byte) (DDP_FLAG_VER1 | (last ? DDP_FLAG_PUSH : 0));
            buf[1] = (byte) ddpSequence;
            buf[2] = (byte) (rgbw ? DDP_TYPE_RGBW : DDP_TYPE_RGB);
            buf[3] = (byte) DDP_ID_DEFAULT;
            buf[4] = (byte) ((offset >>> 24) & 0xFF);
            buf[5] = (byte) ((offset >>> 16) & 0xFF);
            buf[6] = (byte) ((offset >>> 8) & 0xFF);
            buf[7] = (byte) (offset & 0xFF);
            buf[8] = (byte) ((chunk >>> 8) & 0xFF);
            buf[9] = (byte) (chunk & 0xFF);
            System.arraycopy(wire, offset, buf, DDP_HEADER_LEN, chunk);
            p.setData(buf, 0, DDP_HEADER_LEN + chunk);
            sock.send(p);
            sent++;
            offset += chunk;
            remaining -= chunk;
        }
        return sent;
    }

    private int sendDrgb(DatagramSocket sock, InetAddress address, int port, byte[] wire, int leds) throws Exception {
        int count = Math.min(leds, MAX_DRGB_LEDS);
        int payload = count * 3;
        if (wire.length < payload) return 0;
        int size = 2 + payload;
        DatagramPacket p = packetFor(size, address, port);
        buffer[0] = 0x02;
        buffer[1] = REALTIME_TIMEOUT_SECONDS;
        System.arraycopy(wire, 0, buffer, 2, payload);
        p.setData(buffer, 0, size);
        sock.send(p);
        return 1;
    }

    private int sendWarls(DatagramSocket sock, InetAddress address, int port, byte[] wire, int leds) throws Exception {
        int count = Math.min(leds, 255);
        if (wire.length < count * 3) return 0;
        int size = 2 + count * 4;
        DatagramPacket p = packetFor(size, address, port);
        buffer[0] = 0x01;
        buffer[1] = REALTIME_TIMEOUT_SECONDS;
        int dst = 2;
        for (int i = 0; i < count; i++) {
            int src = i * 3;
            buffer[dst++] = (byte) i;
            buffer[dst++] = wire[src];
            buffer[dst++] = wire[src + 1];
            buffer[dst++] = wire[src + 2];
        }
        p.setData(buffer, 0, size);
        sock.send(p);
        return 1;
    }

    private void report(String message) {
        long now = System.currentTimeMillis();
        if (now - lastErrorTime > 3000L) {
            lastErrorTime = now;
            if (errorListener != null) errorListener.onError(message);
        }
    }

    private void closeLocked() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        cachedAddress = null;
        cachedHost = null;
    }

    public void close() {
        synchronized (lock) {
            closeLocked();
        }
    }
}
