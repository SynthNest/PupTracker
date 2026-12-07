package com.puptracker.app.sync;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;

/** One open connection to the partner: a TCP socket, or a UDP stream ({@link UdpLink.Conn}). */
interface Pipe extends Closeable {
    InputStream in() throws IOException;
    OutputStream out() throws IOException;
    void setReadTimeout(int ms) throws IOException;
    String remoteHost();
    @Override void close();

    static Pipe of(final Socket s) {
        return new Pipe() {
            @Override public InputStream in() throws IOException { return s.getInputStream(); }
            @Override public OutputStream out() throws IOException { return s.getOutputStream(); }
            @Override public void setReadTimeout(int ms) throws IOException { s.setSoTimeout(ms); }
            @Override public String remoteHost() { return s.getInetAddress() == null ? "" : s.getInetAddress().getHostAddress(); }
            @Override public void close() { try { s.close(); } catch (IOException ignored) { } }
        };
    }

    static Pipe of(final UdpLink.Conn c) {
        return new Pipe() {
            @Override public InputStream in() { return c.in(); }
            @Override public OutputStream out() { return c.out(); }
            @Override public void setReadTimeout(int ms) { c.setReadTimeout(ms); }
            @Override public String remoteHost() { return c.remoteHost(); }
            @Override public void close() { c.close(); }
        };
    }
}
