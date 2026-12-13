package io.github.stringmanolo.KyaniteAndroid.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** A buffered reader that can hand bytes back, so a protocol can be sniffed without losing them. */
final class Wire {
    private final InputStream in;
    private byte[] buf = new byte[16384];
    private int pos, lim;

    Wire(InputStream in) { this.in = in; }

    private boolean fill() throws IOException {
        int n = in.read(buf, 0, buf.length);
        if (n < 0) return false;
        pos = 0; lim = n;
        return n > 0 || fill();
    }

    int read() throws IOException {
        if (pos == lim && !fill()) return -1;
        return buf[pos++] & 0xff;
    }

    int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        if (pos == lim && !fill()) return -1;
        int n = Math.min(len, lim - pos);
        System.arraycopy(buf, pos, b, off, n);
        pos += n;
        return n;
    }

    static final int TIMEOUT = -2;

    /** Next byte without consuming it; -1 at the end of the stream, [TIMEOUT] if the socket's read timeout passed first. */
    int peekOrTimeout() throws IOException {
        try { return peek(); } catch (java.net.SocketTimeoutException e) { return TIMEOUT; }
    }

    /** Next byte without consuming it, or -1 at the end. */
    int peek() throws IOException {
        if (pos == lim && !fill()) return -1;
        return buf[pos] & 0xff;
    }

    /** Up to [n] bytes that are next, without consuming them (fewer only at the end of the stream). */
    byte[] peekBytes(int n) throws IOException {
        while (lim - pos < n) {
            if (pos > 0 && lim - pos < buf.length / 2) { System.arraycopy(buf, pos, buf, 0, lim - pos); lim -= pos; pos = 0; }
            if (lim == buf.length) break;
            int r;
            try { r = in.read(buf, lim, buf.length - lim); } catch (java.net.SocketTimeoutException e) { break; }   // what is there is all there is for now
            if (r < 0) break;
            lim += r;
        }
        int m = Math.min(n, lim - pos);
        byte[] out = new byte[m];
        System.arraycopy(buf, pos, out, 0, m);
        return out;
    }

    /** Bytes already read from the stream but not yet consumed (so they must not be lost when another reader takes over). */
    byte[] buffered() {
        byte[] out = new byte[lim - pos];
        System.arraycopy(buf, pos, out, 0, out.length);
        return out;
    }

    /** Puts [data] back in front of what is still unread. */
    void unread(byte[] data) {
        byte[] nb = new byte[data.length + (lim - pos) + 16384];
        System.arraycopy(data, 0, nb, 0, data.length);
        System.arraycopy(buf, pos, nb, data.length, lim - pos);
        lim = data.length + (lim - pos);
        pos = 0;
        buf = nb;
    }

    /** One line without its line end (CRLF or LF), as raw bytes; null at the end of the stream; at most 64 KiB. */
    byte[] readLine() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        while (true) {
            int c = read();
            if (c < 0) return o.size() == 0 ? null : o.toByteArray();
            if (c == '\n') break;
            o.write(c);
            if (o.size() > 65536) throw new IOException("line too long");
        }
        byte[] b = o.toByteArray();
        int n = b.length;
        if (n > 0 && b[n - 1] == '\r') n--;
        byte[] r = new byte[n];
        System.arraycopy(b, 0, r, 0, n);
        return r;
    }

    void readFully(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = read(b, off, len);
            if (n < 0) throw new IOException("unexpected end of stream");
            off += n; len -= n;
        }
    }
}
