package com.puptracker.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.puptracker.relay.PupRelay;
import com.puptracker.relay.RouterSetup;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The relay's router setup (UPnP port forwarding), against a pretend home router on this computer. */
public class RouterSetupTest {
    private FakeRouter router;

    @Before public void setUp() throws IOException { router = new FakeRouter(); }
    @After public void tearDown() { router.close(); }

    private RouterSetup find() throws IOException {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        return RouterSetup.find(Collections.singletonList(new InetSocketAddress(lo, router.ssdp.getLocalPort())),
                Collections.singletonList(lo), 2000);
    }

    /** Phones that come in from these prove the router forwards the port (the setup window's ✓, relay 2.9.5). */
    @Test public void onlyInternetIpv4AddressesCountAsComingFromOutside() throws Exception {
        for (String a : new String[]{"203.0.113.7", "8.8.8.8", "73.1.2.3"}) assertTrue(a, PupRelay.isInternetV4(InetAddress.getByName(a)));
        for (String a : new String[]{"10.1.2.3", "192.168.1.5", "172.16.0.1", "127.0.0.1", "169.254.1.1", "100.64.0.1", "100.127.255.1",
                "0.1.2.3", "224.0.0.1", "240.0.0.1", "::1", "2001:db8::1"}) assertFalse(a, PupRelay.isInternetV4(InetAddress.getByName(a)));
    }

    @Test public void findsTheRouterLearnsTheAddressAndForwardsThePort() throws IOException {
        RouterSetup r = find();
        assertNotNull(r);
        assertEquals("203.0.113.7", r.externalAddress());
        assertNull(r.forwardedTo(48400));
        assertEquals(0, r.forward(48400, "Pup Tracker relay"));
        assertEquals("127.0.0.1", r.forwardedTo(48400));
        assertEquals("TCP", router.mappings.get(48400)[3]);
        assertEquals(0, r.forward(48400, "Pup Tracker relay")); // again: fine
        assertTrue(r.unforward(48400));
        assertNull(r.forwardedTo(48400));
    }

    @Test public void neverTakesAPortThatGoesToAnotherDevice() throws IOException {
        router.mappings.put(48400, new String[] { "192.168.1.50", "NAS", "0", "TCP" });
        RouterSetup r = find();
        try {
            r.forward(48400, "Pup Tracker relay");
            fail("took another device's forward");
        } catch (RouterSetup.RouterError e) {
            assertEquals(718, e.code);
            assertTrue(e.getMessage().contains("192.168.1.50"));
        }
        assertEquals("192.168.1.50", router.mappings.get(48400)[0]);
        assertFalse(r.unforward(48400));
        assertEquals("192.168.1.50", router.mappings.get(48400)[0]);
    }

    @Test public void movesItsOwnForwardWhenThisComputerGotANewAddress() throws IOException {
        router.mappings.put(48400, new String[] { "192.168.1.50", "Pup Tracker relay", "0", "TCP" });
        RouterSetup r = find();
        r.forward(48400, "Pup Tracker relay");
        assertEquals("127.0.0.1", router.mappings.get(48400)[0]);
    }

    @Test public void routersThatOnlyAllowForwardsWithAnEndDateGetAWeek() throws IOException {
        router.noForever = true;
        RouterSetup r = find();
        assertEquals(RouterSetup.WEEK_SECONDS, r.forward(48400, "Pup Tracker relay"));
        assertEquals("" + RouterSetup.WEEK_SECONDS, router.mappings.get(48400)[2]);
    }

    @Test public void opensAndRenewsIpv6() throws IOException {
        RouterSetup r = find();
        assertTrue(r.canOpenIpv6());
        String id = r.openIpv6("2001:db8::5", 48400);
        assertFalse(id.isEmpty());
        assertEquals("2001:db8::5|48400|6", router.pinholes.get(id));
        r.renewIpv6(id);
        assertEquals(2, router.pinholeCalls);
        router.v6FirewallOn = false;
        assertEquals("", r.openIpv6("2001:db8::5", 48400)); // nothing to open
    }

    @Test public void ignoresAnAnswerPointingSomewhereElse() throws IOException {
        router.location = "http://127.0.0.2:" + router.http.getLocalPort() + "/desc.xml";
        assertNull(find());
    }

    @Test public void ignoresControlAddressesOnAnotherHost() throws IOException {
        router.controlOverride = "http://10.9.9.9:" + router.http.getLocalPort() + "/ctl/IPConn";
        assertNull(find());
    }

    @Test public void escapesWhatItSends() throws IOException {
        RouterSetup r = find();
        r.forward(48400, "Pup <Tracker> & relay");
        assertEquals("Pup <Tracker> & relay", router.mappings.get(48400)[1]);
    }

    @Test public void checksTheRelayAnswers() throws IOException {
        PupRelay relay = new PupRelay(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)).quiet().start();
        try {
            assertTrue(RouterSetup.relayAnswers("127.0.0.1", relay.port(), 2000));
        } finally {
            relay.close();
        }
        int closed;
        try (ServerSocket s = new ServerSocket(0)) { closed = s.getLocalPort(); }
        assertFalse(RouterSetup.relayAnswers("127.0.0.1", closed, 1000));
    }

    @Test public void knowsWhichAddressesArePublic() {
        assertTrue(RouterSetup.isPublicIpv4("203.0.113.7"));
        assertFalse(RouterSetup.isPublicIpv4("192.168.1.1"));
        assertFalse(RouterSetup.isPublicIpv4("10.0.0.1"));
        assertFalse(RouterSetup.isPublicIpv4("172.20.0.1"));
        assertFalse(RouterSetup.isPublicIpv4("100.72.1.1")); // shared by the internet provider
        assertFalse(RouterSetup.isPublicIpv4("127.0.0.1"));
        assertFalse(RouterSetup.isPublicIpv4("0.0.0.0"));
        assertFalse(RouterSetup.isPublicIpv4(""));
        assertFalse(RouterSetup.isPublicIpv4("example.com"));
    }

    /** A home router that speaks just enough UPnP: discovery, its description, port forwards and IPv6 openings. */
    static final class FakeRouter {
        final DatagramSocket ssdp;
        final ServerSocket http;
        final Map<Integer, String[]> mappings = new ConcurrentHashMap<>(); // port → {client, description, lease, protocol}
        final Map<String, String> pinholes = new ConcurrentHashMap<>();
        volatile String location, controlOverride;
        volatile boolean noForever, v6FirewallOn = true;
        volatile int pinholeCalls, nextId = 1;
        volatile boolean closed;

        FakeRouter() throws IOException {
            InetAddress lo = InetAddress.getByName("127.0.0.1");
            ssdp = new DatagramSocket(new InetSocketAddress(lo, 0));
            http = new ServerSocket(0, 16, lo);
            location = "http://127.0.0.1:" + http.getLocalPort() + "/desc.xml";
            Thread a = new Thread(this::answerSearches);
            a.setDaemon(true);
            a.start();
            Thread b = new Thread(this::serve);
            b.setDaemon(true);
            b.start();
        }

        void close() {
            closed = true;
            ssdp.close();
            try { http.close(); } catch (IOException ignored) { }
        }

        private void answerSearches() {
            byte[] buf = new byte[2048];
            while (!closed) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ssdp.receive(p);
                    if (!new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII).startsWith("M-SEARCH")) continue;
                    byte[] r = ("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=120\r\nST: upnp:rootdevice\r\nLocation: " + location + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII);
                    ssdp.send(new DatagramPacket(r, r.length, p.getSocketAddress()));
                } catch (IOException e) {
                    if (closed) return;
                }
            }
        }

        private void serve() {
            while (!closed) {
                try (Socket s = http.accept()) {
                    s.setSoTimeout(3000);
                    InputStream in = s.getInputStream();
                    ByteArrayOutputStream head = new ByteArrayOutputStream();
                    int c;
                    while ((c = in.read()) >= 0) {
                        head.write(c);
                        if (head.toString("ISO-8859-1").endsWith("\r\n\r\n")) break;
                    }
                    String h = head.toString("ISO-8859-1");
                    int len = 0;
                    Matcher m = Pattern.compile("(?i)content-length:\\s*(\\d+)").matcher(h);
                    if (m.find()) len = Integer.parseInt(m.group(1));
                    byte[] body = new byte[len];
                    int got = 0;
                    while (got < len) { int n = in.read(body, got, len - got); if (n < 0) break; got += n; }
                    String b = new String(body, StandardCharsets.UTF_8);
                    String[] reply = h.startsWith("GET /desc.xml") ? new String[] { "200", description() } : soap(h, b);
                    byte[] out = reply[1].getBytes(StandardCharsets.UTF_8);
                    OutputStream o = s.getOutputStream();
                    o.write(("HTTP/1.1 " + reply[0] + " X\r\nContent-Type: text/xml\r\nContent-Length: " + out.length + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    o.write(out);
                    o.flush();
                } catch (IOException e) {
                    if (closed) return;
                }
            }
        }

        private String description() {
            String ctl = controlOverride != null ? controlOverride : "/ctl/IPConn";
            return "<?xml version=\"1.0\"?><root xmlns=\"urn:schemas-upnp-org:device-1-0\"><device><deviceType>urn:schemas-upnp-org:device:InternetGatewayDevice:1</deviceType>"
                    + "<deviceList><device><deviceList><device><serviceList>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>" + ctl + "</controlURL></service>"
                    + "<service><serviceType>urn:schemas-upnp-org:service:WANIPv6FirewallControl:1</serviceType><controlURL>/ctl/IP6FCtl</controlURL></service>"
                    + "</serviceList></device></deviceList></device></deviceList></device></root>";
        }

        private static String arg(String body, String name) {
            Matcher m = Pattern.compile("<" + name + ">([^<]*)</" + name + ">").matcher(body);
            return m.find() ? m.group(1).replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&") : null;
        }

        private static String ok(String action, String inner) {
            return "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:" + action
                    + "Response xmlns:u=\"x\">" + inner + "</u:" + action + "Response></s:Body></s:Envelope>";
        }

        private static String[] error(int code) {
            return new String[] { "500", "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault>"
                    + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code + "</errorCode><errorDescription>no</errorDescription>"
                    + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>" };
        }

        private String[] soap(String head, String body) {
            Matcher m = Pattern.compile("(?i)soapaction:\\s*\"?[^#]*#(\\w+)").matcher(head);
            String action = m.find() ? m.group(1) : "";
            switch (action) {
                case "GetExternalIPAddress":
                    return new String[] { "200", ok(action, "<NewExternalIPAddress>203.0.113.7</NewExternalIPAddress>") };
                case "GetSpecificPortMappingEntry": {
                    String[] e = mappings.get(Integer.parseInt(arg(body, "NewExternalPort")));
                    if (e == null) return error(714);
                    return new String[] { "200", ok(action, "<NewInternalPort>48400</NewInternalPort><NewInternalClient>" + e[0] + "</NewInternalClient>"
                            + "<NewEnabled>1</NewEnabled><NewPortMappingDescription>" + e[1].replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                            + "</NewPortMappingDescription><NewLeaseDuration>" + e[2] + "</NewLeaseDuration>") };
                }
                case "AddPortMapping": {
                    int port = Integer.parseInt(arg(body, "NewExternalPort"));
                    String lease = arg(body, "NewLeaseDuration");
                    if (noForever && "0".equals(lease)) return error(402);
                    String[] e = mappings.get(port);
                    if (e != null && !e[0].equals(arg(body, "NewInternalClient"))) return error(718);
                    mappings.put(port, new String[] { arg(body, "NewInternalClient"), arg(body, "NewPortMappingDescription"), lease, arg(body, "NewProtocol") });
                    return new String[] { "200", ok(action, "") };
                }
                case "DeletePortMapping":
                    if (mappings.remove(Integer.parseInt(arg(body, "NewExternalPort"))) == null) return error(714);
                    return new String[] { "200", ok(action, "") };
                case "GetFirewallStatus":
                    return new String[] { "200", ok(action, "<FirewallEnabled>" + (v6FirewallOn ? 1 : 0) + "</FirewallEnabled><InboundPinholeAllowed>1</InboundPinholeAllowed>") };
                case "AddPinhole": {
                    pinholeCalls++;
                    String id = "" + nextId++;
                    pinholes.put(id, arg(body, "InternalClient") + "|" + arg(body, "InternalPort") + "|" + arg(body, "Protocol"));
                    return new String[] { "200", ok(action, "<UniqueID>" + id + "</UniqueID>") };
                }
                case "UpdatePinhole":
                    pinholeCalls++;
                    return pinholes.containsKey(arg(body, "UniqueID")) ? new String[] { "200", ok(action, "") } : error(704);
                default:
                    return error(401);
            }
        }
    }
}
