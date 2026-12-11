package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * A small DNS forwarder on 127.0.0.1 (UDP and TCP on the same port). The firewall redirects the environment's port-53 traffic
 * here; every query is relayed to the real upstream servers, and the answers are shown to a [Listener] so it can learn which
 * names the addresses belong to. The listener can also refuse a name before it reaches the network.
 */
public final class DnsServer {
    public interface Listener {
        /** A query arrived. Return -1 to resolve it, or a response code (3 = NXDOMAIN, 5 = REFUSED) to answer it right away. */
        int onQuery(String name, int type);

        /** An answer from the upstream server is about to be handed back to the client. */
        void onAnswer(String name, int type, int rcode, List<DnsMessage.Record> answers);
    }

    private static final int TIMEOUT_MS = 2500;
    private final List<InetSocketAddress> upstream;
    private final Listener listener;
    private DatagramSocket udp;
    private ServerSocket tcp;
    private ExecutorService pool;
    private volatile boolean running;

    public DnsServer(List<InetSocketAddress> upstream, Listener listener) {
        this.upstream = upstream;
        this.listener = listener;
    }

    /** Starts on a free port (UDP and TCP share it) and returns it. */
    public synchronized int start() throws IOException { return start(0); }

    /**
     * Starts listening on 127.0.0.1 and returns the port (UDP and TCP share it). [preferredPort] is tried first; if it is not
     * free (or 0) another free port is used, so the caller must use the returned number.
     */
    public synchronized int start(int preferredPort) throws IOException {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        IOException last = null;
        for (int attempt = 0; attempt < 21 && udp == null; attempt++) {
            int want = (attempt == 0) ? preferredPort : 0;
            if (attempt == 0 && preferredPort <= 0) continue;
            DatagramSocket u = null;
            try {
                u = new DatagramSocket(new InetSocketAddress(lo, want));
                ServerSocket t = new ServerSocket(u.getLocalPort(), 50, lo);
                udp = u; tcp = t;
            } catch (IOException e) {
                last = e;
                if (u != null) u.close();
            }
        }
        if (udp == null) throw last != null ? last : new IOException("no free port");
        running = true;
        pool = Executors.newCachedThreadPool(new ThreadFactory() {
            public Thread newThread(Runnable r) { Thread t = new Thread(r, "kyanite-dns"); t.setDaemon(true); return t; }
        });
        pool.execute(new Runnable() { public void run() { udpLoop(); } });
        pool.execute(new Runnable() { public void run() { tcpLoop(); } });
        return udp.getLocalPort();
    }

    public synchronized void stop() {
        running = false;
        if (udp != null) udp.close();
        try { if (tcp != null) tcp.close(); } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
        udp = null; tcp = null; pool = null;
    }

    // ------------------------------------------------------------------ transport

    private void udpLoop() {
        final DatagramSocket s = udp;
        byte[] buf = new byte[4096];
        while (running) {
            final DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { s.receive(p); } catch (IOException e) { return; }
            final byte[] q = new byte[p.getLength()];
            System.arraycopy(buf, 0, q, 0, q.length);
            final InetAddress from = p.getAddress();
            final int port = p.getPort();
            try {
                pool.execute(new Runnable() {
                    public void run() {
                        byte[] r = handle(q, false);
                        if (r == null) return;
                        try { s.send(new DatagramPacket(r, r.length, from, port)); } catch (IOException ignored) { }
                    }
                });
            } catch (RuntimeException e) { return; }
        }
    }

    private void tcpLoop() {
        final ServerSocket ss = tcp;
        while (running) {
            final Socket c;
            try { c = ss.accept(); } catch (IOException e) { return; }
            try {
                pool.execute(new Runnable() { public void run() { serveTcp(c); } });
            } catch (RuntimeException e) { try { c.close(); } catch (IOException ignored) { } return; }
        }
    }

    private void serveTcp(Socket c) {
        try {
            c.setSoTimeout(30000);
            DataInputStream in = new DataInputStream(c.getInputStream());
            DataOutputStream out = new DataOutputStream(c.getOutputStream());
            while (running) {
                int len;
                try { len = in.readUnsignedShort(); } catch (java.io.EOFException e) { return; }
                byte[] q = new byte[len];
                in.readFully(q);
                byte[] r = handle(q, true);
                if (r == null) return;
                out.writeShort(r.length);
                out.write(r);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { c.close(); } catch (IOException ignored) { }
        }
    }

    // ------------------------------------------------------------------ one query

    /** Answers one query (UDP or TCP). Never throws; returns null only if the packet is too short to answer. */
    byte[] handle(byte[] query, boolean viaTcp) {
        DnsMessage m;
        try {
            m = DnsMessage.parse(query, query.length);
        } catch (IOException e) {
            return DnsMessage.errorResponse(query, query.length, 1);       // FORMERR
        }
        try {
            int policy = listener.onQuery(m.qname, m.qtype);
            if (policy >= 0) return DnsMessage.errorResponse(query, query.length, policy);
        } catch (RuntimeException e) {
            // a broken listener must not take the resolver down: resolve normally
        }
        byte[] reply = null;
        for (InetSocketAddress server : upstream) {
            try {
                reply = viaTcp ? forwardTcp(server, query) : forwardUdp(server, query);
                if (reply != null) break;
            } catch (IOException e) {
                reply = null;
            }
        }
        if (reply == null) return DnsMessage.errorResponse(query, query.length, 2);   // SERVFAIL
        try {
            DnsMessage r = DnsMessage.parse(reply, reply.length);
            listener.onAnswer(m.qname, m.qtype, r.rcode(), r.answers);
        } catch (IOException e) {
            // an answer we cannot read is still handed back untouched
        } catch (RuntimeException e) {
            // see above
        }
        return reply;
    }

    private byte[] forwardUdp(InetSocketAddress server, byte[] query) throws IOException {
        DatagramSocket s = new DatagramSocket();
        try {
            s.setSoTimeout(TIMEOUT_MS);
            s.send(new DatagramPacket(query, query.length, server));
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + TIMEOUT_MS;
            while (true) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try { s.receive(p); } catch (SocketTimeoutException e) { throw new IOException("timeout"); }
                byte[] r = new byte[p.getLength()];
                System.arraycopy(buf, 0, r, 0, r.length);
                if (r.length >= 2 && r[0] == query[0] && r[1] == query[1]) {
                    // truncated: ask again over TCP for the whole answer
                    if (r.length >= 4 && (r[2] & 0x02) != 0) {
                        byte[] full = forwardTcp(server, query);
                        if (full != null) return full;
                    }
                    return r;
                }
                if (System.currentTimeMillis() > deadline) throw new IOException("no matching answer");
            }
        } finally {
            s.close();
        }
    }

    private byte[] forwardTcp(InetSocketAddress server, byte[] query) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(server, TIMEOUT_MS);
            s.setSoTimeout(TIMEOUT_MS * 2);
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            out.writeShort(query.length);
            out.write(query);
            out.flush();
            DataInputStream in = new DataInputStream(s.getInputStream());
            byte[] r = new byte[in.readUnsignedShort()];
            in.readFully(r);
            return r;
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }
}
