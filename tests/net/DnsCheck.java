import io.github.stringmanolo.KyaniteAndroid.net.DnsMessage;
import io.github.stringmanolo.KyaniteAndroid.net.DnsServer;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Plain-Java checks of the DNS forwarder (no JUnit needed): run with tests/net/run.sh */
public class DnsCheck {
    static int failures = 0;
    static void check(String name, boolean ok) { System.out.println((ok ? "PASS " : "FAIL ") + name); if (!ok) failures++; }

    // ---------------------------------------------------------------- packet builders
    static void name(ByteArrayOutputStream o, String n) throws IOException {
        for (String l : n.split("\\.")) { if (l.isEmpty()) continue; o.write(l.length()); o.write(l.getBytes("US-ASCII")); }
        o.write(0);
    }
    static byte[] query(int id, String n, int type) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(id >> 8); o.write(id); o.write(1); o.write(0); o.write(0); o.write(1); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0); o.write(0);
        name(o, n); o.write(type >> 8); o.write(type); o.write(0); o.write(1);
        return o.toByteArray();
    }
    /** recs: {"A"|"AAAA"|"CNAME", data, ownerOffset(int or -1 = question)} ; owners always use a compression pointer. */
    static byte[] response(int id, String qn, int qtype, int rcode, boolean tc, Object[][] recs) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int flags = 0x8180 | (tc ? 0x0200 : 0) | rcode;
        o.write(id >> 8); o.write(id); o.write(flags >> 8); o.write(flags); o.write(0); o.write(1); o.write(0); o.write(recs.length); o.write(0); o.write(0); o.write(0); o.write(0);
        name(o, qn); o.write(qtype >> 8); o.write(qtype); o.write(0); o.write(1);
        int[] cnameTarget = {-1};
        for (Object[] r : recs) {
            int owner = (Integer) r[2] >= 0 ? (Integer) r[2] : 12;
            o.write(0xC0 | (owner >> 8)); o.write(owner);
            String t = (String) r[0];
            int type = t.equals("A") ? 1 : t.equals("AAAA") ? 28 : 5;
            o.write(type >> 8); o.write(type); o.write(0); o.write(1);
            o.write(0); o.write(0); o.write(0); o.write(60);               // ttl 60
            ByteArrayOutputStream d = new ByteArrayOutputStream();
            if (type == 1) d.write(InetAddress.getByName((String) r[1]).getAddress());
            else if (type == 28) d.write(InetAddress.getByName((String) r[1]).getAddress());
            else { cnameTarget[0] = o.size() + 2; name(d, (String) r[1]); }
            o.write(d.size() >> 8); o.write(d.size()); o.write(d.toByteArray());
        }
        return o.toByteArray();
    }

    // ---------------------------------------------------------------- mock upstream
    static final Map<String, AtomicInteger> seen = Collections.synchronizedMap(new HashMap<String, AtomicInteger>());
    static byte[] upstreamAnswer(byte[] q, boolean tcp) throws IOException {
        DnsMessage m = DnsMessage.parse(q, q.length);
        int id = ((q[0] & 0xff) << 8) | (q[1] & 0xff);
        synchronized (seen) { AtomicInteger c = seen.get(m.qname); if (c == null) { c = new AtomicInteger(); seen.put(m.qname, c); } c.incrementAndGet(); }
        if (m.qname.equals("www.example.com")) {
            // CNAME www.example.com -> cdn.example.net (rdata starts at 12+question; owner of the next records points into it)
            int qlen = 12 + (1 + 3 + 1 + 7 + 1 + 3 + 1) + 4;                       // www.example.com + type/class
            int rdata = qlen + 2 + 10;                                              // after owner pointer + type/class/ttl/rdlen
            return response(id, "www.example.com", m.qtype, 0, false, new Object[][]{
                {"CNAME", "cdn.example.net", -1}, {"A", "93.184.216.34", rdata}, {"AAAA", "2001:db8::1", rdata}});
        }
        if (m.qname.equals("big.test")) {
            if (!tcp) return response(id, "big.test", m.qtype, 0, true, new Object[0][]);
            return response(id, "big.test", m.qtype, 0, false, new Object[][]{{"A", "10.9.8.7", -1}});
        }
        return response(id, m.qname, m.qtype, 3, false, new Object[0][]);           // NXDOMAIN
    }

    static int startUpstream() throws Exception {
        final DatagramSocket u = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        final ServerSocket t = new ServerSocket(u.getLocalPort(), 10, InetAddress.getByName("127.0.0.1"));
        Thread tu = new Thread(new Runnable() { public void run() {
            byte[] buf = new byte[2048];
            while (true) try {
                DatagramPacket p = new DatagramPacket(buf, buf.length); u.receive(p);
                byte[] q = Arrays.copyOf(buf, p.getLength());
                byte[] r = upstreamAnswer(q, false);
                u.send(new DatagramPacket(r, r.length, p.getAddress(), p.getPort()));
            } catch (Exception e) { return; } } });
        tu.setDaemon(true); tu.start();
        Thread tt = new Thread(new Runnable() { public void run() {
            while (true) try {
                final Socket c = t.accept();
                DataInputStream in = new DataInputStream(c.getInputStream()); DataOutputStream out = new DataOutputStream(c.getOutputStream());
                byte[] q = new byte[in.readUnsignedShort()]; in.readFully(q);
                byte[] r = upstreamAnswer(q, true);
                out.writeShort(r.length); out.write(r); out.flush(); c.close();
            } catch (Exception e) { return; } } });
        tt.setDaemon(true); tt.start();
        return u.getLocalPort();
    }

    // ---------------------------------------------------------------- clients
    static byte[] udp(int port, byte[] q) throws IOException {
        DatagramSocket s = new DatagramSocket(); s.setSoTimeout(8000);
        s.send(new DatagramPacket(q, q.length, InetAddress.getByName("127.0.0.1"), port));
        byte[] b = new byte[4096]; DatagramPacket p = new DatagramPacket(b, b.length); s.receive(p); s.close();
        return Arrays.copyOf(b, p.getLength());
    }

    public static void main(String[] args) throws Exception {
        int up = startUpstream();
        final List<String> asked = Collections.synchronizedList(new ArrayList<String>());
        final Map<String, String> table = Collections.synchronizedMap(new HashMap<String, String>());
        final List<DnsMessage.Record> lastRecords = Collections.synchronizedList(new ArrayList<DnsMessage.Record>());
        DnsServer.Listener l = new DnsServer.Listener() {
            public int onQuery(String name, int type) { asked.add(name); return name.equals("blocked.test") ? 3 : -1; }
            public void onAnswer(String name, int type, int rcode, List<DnsMessage.Record> answers) {
                lastRecords.clear(); lastRecords.addAll(answers);
                for (DnsMessage.Record r : answers) if (r.address != null) table.put(DnsMessage.key(r.address), name);
            }
        };
        DnsServer srv = new DnsServer(Arrays.asList(new InetSocketAddress("127.0.0.1", up)), l);
        int port = srv.start();

        // 1 + 2: UDP, CNAME chain, compression pointers into rdata, names learned
        byte[] r = udp(port, query(0x1234, "WWW.Example.COM", 1));
        DnsMessage m = DnsMessage.parse(r, r.length);
        check("UDP answer keeps the id and is a response", m.id == 0x1234 && m.isResponse() && m.rcode() == 0);
        check("the listener saw the lower-cased name", asked.contains("www.example.com"));
        check("answers parsed (CNAME + A + AAAA, owners resolved through pointers)", m.answers.size() == 3
            && m.answers.get(0).type == 5 && m.answers.get(0).data.equals("cdn.example.net")
            && m.answers.get(1).name.equals("cdn.example.net") && m.answers.get(1).data.equals("93.184.216.34")
            && m.answers.get(2).name.equals("cdn.example.net") && m.answers.get(2).type == 28);
        check("addresses are learned for the QUERIED name", "www.example.com".equals(table.get(DnsMessage.ipKey("93.184.216.34"))));
        check("an IPv4-mapped IPv6 address finds the same entry", "www.example.com".equals(table.get(DnsMessage.ipKey("::ffff:93.184.216.34"))));
        check("an IPv6 address written in another form finds the entry", "www.example.com".equals(table.get(DnsMessage.ipKey("2001:0db8:0000::1"))));
        check("not an IP literal -> null (no DNS lookup is ever done)", DnsMessage.ipKey("example.com") == null && DnsMessage.ipKey("") == null && DnsMessage.ipKey("1.2.3") == null);

        // 3: truncated UDP answer -> the full one over TCP
        r = udp(port, query(7, "big.test", 1)); m = DnsMessage.parse(r, r.length);
        check("a truncated UDP answer is replaced by the full TCP one", !m.truncated() && m.answers.size() == 1 && m.answers.get(0).data.equals("10.9.8.7"));

        // 4: policy answer, the network is not touched
        r = udp(port, query(0x4444, "blocked.test", 1)); m = DnsMessage.parse(r, r.length);
        check("a blocked name gets NXDOMAIN with its id and question", m.id == 0x4444 && m.rcode() == 3 && m.qname.equals("blocked.test") && m.isResponse());
        check("a blocked name never reaches the upstream", !seen.containsKey("blocked.test"));

        // 5: TCP, two queries on one connection
        Socket c = new Socket("127.0.0.1", port); c.setSoTimeout(8000);
        DataOutputStream out = new DataOutputStream(c.getOutputStream()); DataInputStream in = new DataInputStream(c.getInputStream());
        byte[] q1 = query(0x0101, "www.example.com", 1), q2 = query(0x0202, "big.test", 1);
        out.writeShort(q1.length); out.write(q1); out.writeShort(q2.length); out.write(q2); out.flush();
        byte[] a1 = new byte[in.readUnsignedShort()]; in.readFully(a1); byte[] a2 = new byte[in.readUnsignedShort()]; in.readFully(a2);
        c.close();
        check("TCP: two queries, two answers, in order", DnsMessage.parse(a1, a1.length).id == 0x0101 && DnsMessage.parse(a2, a2.length).id == 0x0202);

        // 6: garbage and a compression loop do not hang or kill the server
        DatagramSocket s = new DatagramSocket(); s.setSoTimeout(3000);
        s.send(new DatagramPacket(new byte[]{1, 2, 3, 4, 5}, 5, InetAddress.getByName("127.0.0.1"), port));
        byte[] buf = new byte[512]; DatagramPacket p = new DatagramPacket(buf, buf.length);
        boolean got = true; try { s.receive(p); } catch (SocketTimeoutException e) { got = false; }
        check("a 5-byte packet is answered (FORMERR) or ignored, never crashes", !got || ((buf[3] & 0xF) == 1));
        byte[] loop = new byte[]{0x55, 0x55, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, (byte) 0xC0, 12, 0, 1, 0, 1};
        r = udp(port, loop);
        check("a pointer loop in the question gets FORMERR with the id", (r[0] & 0xff) == 0x55 && (r[3] & 0xF) == 1);
        r = udp(port, query(9, "www.example.com", 1));
        check("the server still works after garbage", DnsMessage.parse(r, r.length).answers.size() == 3);

        // 7: upstream unreachable -> SERVFAIL, in a bounded time
        ServerSocket dead = new ServerSocket(0); int deadPort = dead.getLocalPort(); dead.close();
        DnsServer broken = new DnsServer(Arrays.asList(new InetSocketAddress("127.0.0.1", deadPort)), l);
        int bp = broken.start();
        long t0 = System.currentTimeMillis();
        r = udp(bp, query(0x7777, "www.example.com", 1));
        check("no upstream: SERVFAIL with the id, in under 8 s", (r[3] & 0xF) == 2 && (r[0] & 0xff) == 0x77 && System.currentTimeMillis() - t0 < 8000);
        // a second upstream rescues it
        DnsServer two = new DnsServer(Arrays.asList(new InetSocketAddress("127.0.0.1", deadPort), new InetSocketAddress("127.0.0.1", up)), l);
        int tp = two.start();
        r = udp(tp, query(0x8888, "www.example.com", 1));
        check("the next upstream is tried when the first one is down", DnsMessage.parse(r, r.length).answers.size() == 3);

        // 8: parse-level checks
        byte[] er = DnsMessage.errorResponse(query(0xABCD, "x.test", 1), query(0xABCD, "x.test", 1).length, 5);
        DnsMessage em = DnsMessage.parse(er, er.length);
        check("errorResponse echoes id + question, sets QR/RA and the code", em.id == 0xABCD && em.qname.equals("x.test") && em.rcode() == 5 && (er[3] & 0x80) != 0 && em.answers.isEmpty());

        // 9: a chosen port is used when it is free, another one when it is not
        ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")); int free = probe.getLocalPort(); probe.close();
        DnsServer onFixed = new DnsServer(Arrays.asList(new InetSocketAddress("127.0.0.1", up)), l);
        int fp = onFixed.start(free);
        check("the preferred port is used when free (UDP and TCP)", fp == free);
        r = udp(fp, query(0x0A0A, "www.example.com", 1));
        check("...and it answers there", DnsMessage.parse(r, r.length).answers.size() == 3);
        Socket tcpc = new Socket("127.0.0.1", fp); tcpc.close();
        DnsServer onBusy = new DnsServer(Arrays.asList(new InetSocketAddress("127.0.0.1", up)), l);
        int bp2 = onBusy.start(free);
        check("a busy preferred port falls back to another free one", bp2 != free && bp2 > 0);
        r = udp(bp2, query(0x0B0B, "www.example.com", 1));
        check("...which answers too", DnsMessage.parse(r, r.length).answers.size() == 3);
        onFixed.stop(); onBusy.stop();

        srv.stop(); broken.stop(); two.stop();
        System.out.println(failures == 0 ? "ALL OK" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
