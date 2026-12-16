package io.github.stringmanolo.KyaniteAndroid.net;

/** The connection an exchange travels on. */
public final class ConnInfo {
    public String host = "";        // the name the client asked for (SNI / Host), or the address
    public String ip = "";          // where the connection really goes
    public int port;
    public boolean tls;
    public String exe = "";         // the program that made it, if known
    public String cmd = "";
    public int pid;
    /** True for a connection that arrived at one of our listeners, on its way to a server of this device. */
    public boolean inbound;
    /** Inbound: the name of the listener, and who connected ("ip:port"). */
    public String listener = "";
    public String peer = "";
    /** Inbound: the address of the client alone (no port). */
    public String peerIp = "";
    /** Inbound: believe and extend an X-Forwarded-For that came with the request (we are behind another proxy). */
    public boolean trustForwarded;
}
