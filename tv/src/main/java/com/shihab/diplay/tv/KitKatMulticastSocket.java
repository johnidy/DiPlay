package com.shihab.diplay.tv;

import java.io.IOException;
import java.net.MulticastSocket;
import java.net.SocketAddress;

/**
 * Workaround for an Android 4.4 (KitKat) libcore bug where {@code new MulticastSocket(SocketAddress)}
 * calls {@code DatagramSocket(SocketAddress)} and binds BEFORE setting {@code SO_REUSEADDR=true},
 * causing {@code EADDRINUSE} on UDP 5353 whenever another app or dual-stack JmDNS instance is active.
 */
public final class KitKatMulticastSocket extends MulticastSocket {
    public KitKatMulticastSocket(SocketAddress bindAddress) throws IOException {
        super((SocketAddress) null);
        setReuseAddress(true);
        if (bindAddress != null) {
            bind(bindAddress);
        }
    }
}
