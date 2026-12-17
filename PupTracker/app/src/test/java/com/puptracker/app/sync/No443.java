package com.puptracker.app.sync;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

/**
 * Tests that expect "nothing answers there": point the app's "web on 443" way at a port nobody listens on. A relay
 * running on the test computer (PupRelay 2.9.11 answers on 443 too) would otherwise answer for every refused address.
 */
final class No443 {
    private No443() { }

    static void on() throws IOException {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { RelayTransport.webPort = ss.getLocalPort(); }
    }

    static void off() { RelayTransport.webPort = RelayTransport.WEB_PORT; }
}
