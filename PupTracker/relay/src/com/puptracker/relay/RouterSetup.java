package com.puptracker.relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sets up the home router so phones can reach the relay from the internet, without the person having to find the
 * router's settings page: it asks the router (UPnP, which most home routers speak) to forward the relay's TCP port to
 * this computer, and to open it for this computer's IPv6 address where the router supports that. It also asks the
 * router for the home's public IPv4 address, so no outside "what's my IP" service is needed.
 *
 * <p>It only ever talks to the router on the home network: an answer from anything that isn't a private or
 * link-local address is ignored, the router's description must come from the same address that answered, and every
 * control address must be on that same router. It never removes or replaces a forward that points at another device.
 *
 * <p>Plain Java 11+, no libraries (the setup window and tests use it; the relay itself doesn't need it).
 */
public final class RouterSetup {
    public static final String WAN_IP2 = "urn:schemas-upnp-org:service:WANIPConnection:2";
    public static final String WAN_IP1 = "urn:schemas-upnp-org:service:WANIPConnection:1";
    public static final String WAN_PPP1 = "urn:schemas-upnp-org:service:WANPPPConnection:1";
    public static final String V6_FIREWALL = "urn:schemas-upnp-org:service:WANIPv6FirewallControl:1";
    static final InetSocketAddress SSDP = new InetSocketAddress("239.255.255.250", 1900);
    static final int MAX_DOC = 128 * 1024;
    /** A forward that asks for no end date; routers that won't do that get one this long, renewed while running. */
    public static final int WEEK_SECONDS = 7 * 24 * 3600;
    /** IPv6 openings last at most a day (the standard's limit); the relay renews them. */
    public static final int DAY_SECONDS = 24 * 3600;

    /** A router said no (UPnP error code and its words). */
    public static final class RouterError extends IOException {
        public final int code;
        RouterError(int code, String text) { super("router said " + code + (text.isEmpty() ? "" : " " + text)); this.code = code; }
    }

    public final InetAddress router;       // the router that answered
    public final InetAddress localAddress; // this computer, as the router sees it
    public final String location;          // where its description came from
    final URL control;                     // port forwarding (WANIPConnection or WANPPPConnection)
    final String service;
    final URL v6Control;                   // IPv6 openings, or null
    public int timeoutMs = 4000;

    private RouterSetup(InetAddress router, InetAddress localAddress, String location, URL control, String service, URL v6Control) {
        this.router = router; this.localAddress = localAddress; this.location = location;
        this.control = control; this.service = service; this.v6Control = v6Control;
    }

    public boolean canOpenIpv6() { return v6Control != null; }

    // ---------------------------------------------------------------- finding the router

    /** Looks for the home router on every network this computer is on. Returns null when none answers. */
    public static RouterSetup find(int waitMs) throws IOException {
        List<InetAddress> from = new ArrayList<>();
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try { if (!n.isUp() || n.isLoopback() || !n.supportsMulticast()) continue; } catch (IOException e) { continue; }
            for (InetAddress a : Collections.list(n.getInetAddresses())) if (a instanceof Inet4Address && isLocal(a)) from.add(a);
        }
        if (from.isEmpty()) return null;
        return find(Collections.singletonList(SSDP), from, waitMs);
    }

    /** Asks {@code targets} (normally the UPnP multicast address) from each of {@code from}; first usable router wins. */
    public static RouterSetup find(List<InetSocketAddress> targets, List<InetAddress> from, int waitMs) throws IOException {
        List<DatagramSocket> sockets = new ArrayList<>();
        try {
            for (InetAddress a : from) {
                DatagramSocket s;
                try { s = new DatagramSocket(new InetSocketAddress(a, 0)); } catch (IOException e) { continue; }
                sockets.add(s);
                for (InetSocketAddress t : targets) for (String st : new String[] {
                        "urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:InternetGatewayDevice:2", WAN_IP1 }) {
                    byte[] q = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    try { s.send(new DatagramPacket(q, q.length, t)); } catch (IOException ignored) { /* that network can't send it */ }
                }
            }
            if (sockets.isEmpty()) return null;
            List<String> tried = new ArrayList<>();
            long end = System.currentTimeMillis() + waitMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                for (DatagramSocket s : sockets) {
                    s.setSoTimeout(100);
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try { s.receive(p); } catch (SocketTimeoutException e) { continue; }
                    InetAddress who = p.getAddress();
                    if (!isLocal(who) && !who.isLoopbackAddress()) continue;
                    String loc = header(new String(p.getData(), 0, p.getLength(), StandardCharsets.ISO_8859_1), "location");
                    if (loc == null || tried.contains(loc)) continue;
                    tried.add(loc);
                    RouterSetup r = describe(loc, who, s.getLocalAddress());
                    if (r != null) return r;
                }
            }
            return null;
        } finally {
            for (DatagramSocket s : sockets) s.close();
        }
    }

    /** Reads a router's description; null when it isn't one we can use, or it points anywhere but itself. */
    static RouterSetup describe(String location, InetAddress who, InetAddress local) {
        try {
            URL loc = new URL(location);
            if (!"http".equals(loc.getProtocol()) || !sameHost(loc, who)) return null;
            String doc = new String(fetch(loc, null, null, 4000).body, StandardCharsets.UTF_8);
            String base = first(doc, "URLBase");
            URL baseUrl = loc;
            if (base != null && !base.trim().isEmpty()) {
                URL b = new URL(base.trim());
                if (sameHost(b, who) && "http".equals(b.getProtocol())) baseUrl = b;
            }
            URL v6 = null;
            List<Object[]> candidates = new ArrayList<>(); // {rank, url, type}
            Matcher m = Pattern.compile("<(?:\\w+:)?service>(.*?)</(?:\\w+:)?service>", Pattern.DOTALL).matcher(doc);
            while (m.find()) {
                String type = first(m.group(1), "serviceType"), url = first(m.group(1), "controlURL");
                if (type == null || url == null) continue;
                type = type.trim();
                URL u = new URL(baseUrl, url.trim());
                if (!"http".equals(u.getProtocol()) || !sameHost(u, who)) continue;
                int rank = type.equals(WAN_IP2) ? 0 : type.equals(WAN_IP1) ? 1 : type.equals(WAN_PPP1) ? 2 : 99;
                if (rank < 99) candidates.add(new Object[] { rank, u, type });
                if (type.equals(V6_FIREWALL) && v6 == null) v6 = u;
            }
            if (candidates.isEmpty()) return null;
            candidates.sort((a, b) -> Integer.compare((Integer) a[0], (Integer) b[0]));
            if (local == null || local.isAnyLocalAddress()) local = localTowards(who);
            // A router can list a connection that isn't the one in use (a PPP one on a cable modem): prefer the one that
            // knows a public address, then any that answers.
            RouterSetup answered = null;
            for (Object[] c : candidates) {
                RouterSetup r = new RouterSetup(who, local, location, (URL) c[1], (String) c[2], v6);
                try {
                    if (isPublicIpv4(r.externalAddress())) return r;
                    if (answered == null) answered = r;
                } catch (RouterError e) {
                    if (answered == null) answered = r;
                } catch (IOException e) { /* that one doesn't answer */ }
            }
            return answered;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- what we ask the router

    /** The home's public IPv4 address, as the router knows it. "" if it has none (another router in front of it). */
    public String externalAddress() throws IOException {
        String a = call(control, service, "GetExternalIPAddress", new String[0], "NewExternalIPAddress");
        return a == null ? "" : a.trim();
    }

    /** Where the router sends TCP {@code port} from the internet now ("address" of the device), or null if nowhere. */
    public String forwardedTo(int port) throws IOException {
        String[] m = mapping(port);
        return m == null ? null : m[0];
    }

    /** The forward of TCP {@code port}: {device address, its description}, or null when there's none. */
    String[] mapping(int port) throws IOException {
        String doc;
        try {
            doc = callDoc(control, service, "GetSpecificPortMappingEntry",
                    new String[] { "NewRemoteHost", "", "NewExternalPort", "" + port, "NewProtocol", "TCP" });
        } catch (RouterError e) {
            if (e.code == 714 || e.code == 402) return null; // no such forward
            throw e;
        }
        String client = first(doc, "NewInternalClient"), what = first(doc, "NewPortMappingDescription");
        if (client == null || client.trim().isEmpty()) return null;
        return new String[] { unescape(client.trim()), what == null ? "" : unescape(what.trim()) };
    }

    /**
     * Asks the router to send TCP {@code port} from the internet to this computer. Does nothing harmful if it already
     * does. A forward this relay made earlier for this computer's old address (the router gave it a new one) is moved.
     * Throws a {@link RouterError} with code 718 when the port already goes to another device: that's left alone.
     * Returns how long the forward lasts in seconds (0 = until removed).
     */
    public int forward(int port, String description) throws IOException {
        String me = localAddress.getHostAddress();
        String[] now = mapping(port);
        if (now != null && !now[0].equals(me)) {
            if (!now[1].equals(description)) throw new RouterError(718, "already forwarded to " + now[0]);
            call(control, service, "DeletePortMapping", new String[] { "NewRemoteHost", "", "NewExternalPort", "" + port, "NewProtocol", "TCP" }, null);
        }
        String[] args = { "NewRemoteHost", "", "NewExternalPort", "" + port, "NewProtocol", "TCP", "NewInternalPort", "" + port,
                "NewInternalClient", me, "NewEnabled", "1", "NewPortMappingDescription", description, "NewLeaseDuration", "0" };
        try {
            call(control, service, "AddPortMapping", args, null);
            return 0;
        } catch (RouterError e) {
            if (e.code == 718) throw e;
            args[args.length - 1] = "" + WEEK_SECONDS; // some routers only allow forwards with an end date
            call(control, service, "AddPortMapping", args, null);
            return WEEK_SECONDS;
        }
    }

    /** Removes the forward of {@code port}, but only if it points at this computer. */
    public boolean unforward(int port) throws IOException {
        String now = forwardedTo(port);
        if (now == null || !now.trim().equals(localAddress.getHostAddress())) return false;
        call(control, service, "DeletePortMapping", new String[] { "NewRemoteHost", "", "NewExternalPort", "" + port, "NewProtocol", "TCP" }, null);
        return true;
    }

    /**
     * Opens TCP {@code port} on this computer's IPv6 address {@code address} in the router's firewall, for a day.
     * Returns the router's id for the opening ("" when its IPv6 firewall is off, so nothing is needed).
     */
    public String openIpv6(String address, int port) throws IOException {
        if (v6Control == null) throw new RouterError(0, "can't open IPv6 ports");
        String on = call(v6Control, V6_FIREWALL, "GetFirewallStatus", new String[0], "FirewallEnabled");
        if (on != null && on.trim().equals("0")) return "";
        String id = call(v6Control, V6_FIREWALL, "AddPinhole", new String[] { "RemoteHost", "", "RemotePort", "0", "InternalClient", address,
                "InternalPort", "" + port, "Protocol", "6", "LeaseTime", "" + DAY_SECONDS }, "UniqueID");
        return id == null ? "" : id.trim();
    }

    /** Keeps an IPv6 opening going for another day. */
    public void renewIpv6(String id) throws IOException {
        if (v6Control == null || id == null || id.isEmpty()) return;
        call(v6Control, V6_FIREWALL, "UpdatePinhole", new String[] { "UniqueID", id, "NewLeaseTime", "" + DAY_SECONDS }, null);
    }

    // ---------------------------------------------------------------- checks

    /** True when something at host:port answers like the relay's web page. */
    public static boolean relayAnswers(String host, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream out = s.getOutputStream();
            out.write("GET / HTTP/1.0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while (b.size() < 8192 && (n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8").contains("Relay is running");
        } catch (IOException e) {
            return false;
        }
    }

    /** Private (10/8, 172.16/12, 192.168/16), shared (100.64/10) or link-local: somewhere on the home network. */
    public static boolean isLocal(InetAddress a) {
        if (a.isSiteLocalAddress() || a.isLinkLocalAddress()) return true;
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 255) == 100 && (b[1] & 0xC0) == 64;
    }

    /** A public IPv4 address (not private, shared, loopback or link-local): one phones can reach from outside. */
    public static boolean isPublicIpv4(String s) {
        try {
            if (s == null || !s.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return false;
            InetAddress a = InetAddress.getByName(s);
            return !isLocal(a) && !a.isLoopbackAddress() && !a.isAnyLocalAddress() && !a.isMulticastAddress() && (a.getAddress()[0] & 255) != 0;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- plumbing

    static InetAddress localTowards(InetAddress router) throws IOException {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(router, 1900);
            return s.getLocalAddress();
        }
    }

    private String call(URL url, String type, String action, String[] args, String want) throws IOException {
        String doc = callDoc(url, type, action, args);
        if (want == null) return null;
        String v = first(doc, want);
        return v == null ? null : unescape(v);
    }

    private String callDoc(URL url, String type, String action, String[] args) throws IOException {
        StringBuilder body = new StringBuilder("<?xml version=\"1.0\"?>\r\n<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + action + " xmlns:u=\"" + type + "\">");
        for (int i = 0; i < args.length; i += 2) body.append('<').append(args[i]).append('>').append(escape(args[i + 1])).append("</").append(args[i]).append('>');
        body.append("</u:").append(action).append("></s:Body></s:Envelope>\r\n");
        Reply r = fetch(url, body.toString().getBytes(StandardCharsets.UTF_8), "\"" + type + "#" + action + "\"", timeoutMs);
        String doc = new String(r.body, StandardCharsets.UTF_8);
        if (r.status != 200) {
            String code = first(doc, "errorCode"), text = first(doc, "errorDescription");
            int c;
            try { c = code == null ? r.status : Integer.parseInt(code.trim()); } catch (NumberFormatException e) { c = r.status; }
            throw new RouterError(c, text == null ? "" : unescape(text.trim()));
        }
        return doc;
    }

    private static final class Reply { int status; byte[] body; }

    private static Reply fetch(URL url, byte[] post, String soapAction, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setUseCaches(false);
        if (post != null) {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            c.setRequestProperty("SOAPAction", soapAction);
            c.setFixedLengthStreamingMode(post.length);
            try (OutputStream o = c.getOutputStream()) { o.write(post); }
        }
        Reply r = new Reply();
        try {
            r.status = c.getResponseCode();
            InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            if (in != null) try (InputStream i = in) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = i.read(buf)) > 0) {
                    if (b.size() + n > MAX_DOC) throw new IOException("answer too big");
                    b.write(buf, 0, n);
                }
            }
            r.body = b.toByteArray();
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static boolean sameHost(URL u, InetAddress who) {
        try {
            String h = u.getHost();
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            // Only literal addresses: a name could be looked up to somewhere else.
            if (!h.matches("[0-9.]+") && !h.contains(":")) return false;
            return InetAddress.getByName(h).equals(who);
        } catch (IOException e) {
            return false;
        }
    }

    static String header(String response, String name) {
        for (String line : response.split("\r?\n")) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().toLowerCase(Locale.ROOT).equals(name)) return line.substring(c + 1).trim();
        }
        return null;
    }

    /** The text of the first {@code <tag>} (any namespace prefix); null when there's none. Never expands entities. */
    static String first(String doc, String tag) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + tag + "(?:\\s[^>]*)?>([^<]*)</(?:\\w+:)?" + tag + ">").matcher(doc);
        return m.find() ? m.group(1) : null;
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }
}
