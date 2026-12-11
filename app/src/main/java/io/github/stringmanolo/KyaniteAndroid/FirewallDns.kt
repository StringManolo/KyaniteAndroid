package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import io.github.stringmanolo.KyaniteAndroid.net.DnsMessage
import io.github.stringmanolo.KyaniteAndroid.net.DnsServer
import java.net.InetSocketAddress

/**
 * Which names do the addresses belong to? Learned from the answers that pass through the local DNS ([FirewallDns]), so the
 * questions, rules and logs can talk about "example.com" and not only about 93.184.216.34. An address keeps a name for at
 * least five minutes (connections are made later than the lookup) and at most a day.
 */
object FwHosts {
    private class Name(val name: String, var expires: Long)
    private class Slot(val ip: String, val names: MutableList<Name>)

    private val slots = HashMap<String, Slot>()

    @Synchronized fun learn(qname: String, records: List<DnsMessage.Record>) {
        val now = System.currentTimeMillis()
        if (slots.size > 8192) slots.values.removeAll { s -> s.names.none { it.expires > now } }
        for (r in records) {
            val a = r.address ?: continue
            val ttl = r.ttl.coerceIn(300L, 86400L) * 1000L
            val slot = slots.getOrPut(DnsMessage.key(a)) { Slot(r.data, ArrayList()) }
            // the name that was asked for, and the name the address record is filed under when that is another (a CNAME chain)
            for (n in listOf(qname, r.name).distinct()) {
                if (n.isEmpty()) continue
                val e = slot.names.firstOrNull { it.name == n }
                if (e != null) e.expires = now + ttl else slot.names.add(Name(n, now + ttl))
            }
            while (slot.names.size > 8) slot.names.removeAt(0)
        }
    }

    /** Names of [ip], most recently learned first. */
    @Synchronized fun names(ip: String): List<String> {
        val key = DnsMessage.ipKey(ip) ?: return emptyList()
        val now = System.currentTimeMillis()
        return slots[key]?.names?.filter { it.expires > now }?.map { it.name }?.reversed() ?: emptyList()
    }

    /** [address, names...] for the command's "hosts" listing. */
    @Synchronized fun dump(): List<Pair<String, List<String>>> {
        val now = System.currentTimeMillis()
        return slots.values.mapNotNull { s ->
            val n = s.names.filter { it.expires > now }.map { it.name }.reversed()
            if (n.isEmpty()) null else Pair(s.ip, n)
        }.sortedBy { it.first }
    }
}

/**
 * The resolver the environment's port-53 traffic is redirected to while "Resolve names" is on. It forwards every query to the
 * real DNS servers (the ones of the current network, or the ones the user typed), learns names for [FwHosts], writes DNS
 * lines to the log, and refuses names that a domain-only rule denies (NXDOMAIN).
 */
class FirewallDns(private val ctx: Context, private val scope: String) {
    private var server: DnsServer? = null
    var port = 0
        private set

    fun start() {
        val s = DnsServer(upstream(), object : DnsServer.Listener {
            override fun onQuery(name: String, type: Int): Int {
                if (FwRules.dnsBlocked(scope, name)) {
                    FwLog.recordDns(scope, name, type, 3, emptyList(), true)
                    return 3   // NXDOMAIN
                }
                return -1
            }

            override fun onAnswer(name: String, type: Int, rcode: Int, answers: List<DnsMessage.Record>) {
                FwHosts.learn(name, answers)
                FwLog.recordDns(scope, name, type, rcode, answers.filter { it.address != null }.map { it.data }, false)
            }
        })
        port = s.start(Cfg.fwDnsPort)
        if (port != Cfg.fwDnsPort) {
            Firewall.notice = L.f("DNS port %d was busy: the local DNS listens on %d instead.", Cfg.fwDnsPort, port)
        }
        server = s
    }

    fun stop() {
        server?.stop()
        server = null
    }

    /** The user's own servers if set (comma separated IPs), else the ones of the active network, else 1.1.1.1 and 8.8.8.8. */
    private fun upstream(): List<InetSocketAddress> {
        val out = ArrayList<InetSocketAddress>()
        for (t in Cfg.fwDnsUpstream.split(',', ' ', ';')) {
            val ip = t.trim()
            if (ip.isNotEmpty() && FwMatch.literal(ip) != null) out.add(InetSocketAddress(java.net.InetAddress.getByName(ip), 53))
        }
        if (out.isEmpty()) {
            try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val lp = cm.getLinkProperties(cm.activeNetwork)
                lp?.dnsServers?.forEach { out.add(InetSocketAddress(it, 53)) }
            } catch (e: Exception) {
                Log.w("FirewallDns", "cannot read the system DNS servers: $e")
            }
        }
        if (out.isEmpty()) {
            out.add(InetSocketAddress(java.net.InetAddress.getByName("1.1.1.1"), 53))
            out.add(InetSocketAddress(java.net.InetAddress.getByName("8.8.8.8"), 53))
        }
        return out
    }
}
