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
}
