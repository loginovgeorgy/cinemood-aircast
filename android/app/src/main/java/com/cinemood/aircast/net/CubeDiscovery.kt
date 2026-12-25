package com.cinemood.aircast.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredCube(
    val ip: String,
    val name: String,
    val model: String = "AirReceiver"
)

object CubeDiscovery {

    const val AIRPLAY_PORT = 7000
    private val RE_FRIENDLY_NAME = Regex("<friendlyName>([^<]+)</friendlyName>")

    suspend fun discover(context: Context, timeoutMs: Long = 3500L): List<DiscoveredCube> =
        withContext(Dispatchers.IO) {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val multicastLock = wifiManager?.createMulticastLock("cinemood_aircast_discovery")?.apply {
                setReferenceCounted(true)
                try {
                    acquire()
                } catch (_: Exception) {
                }
            }

            val found = ConcurrentHashMap<String, DiscoveredCube>()
            try {
                coroutineScope {
                    val ssdpJob = async { discoverViaSsdp(found, timeoutMs) }
                    val nsdJob = async { discoverViaNsd(context, found, timeoutMs) }
                    val tcpJob = async { discoverViaSubnetTcpScan(found) }
                    ssdpJob.await()
                    nsdJob.await()
                    tcpJob.await()
                }
            } finally {
                try {
                    if (multicastLock?.isHeld == true) multicastLock.release()
                } catch (_: Exception) {
                }
            }

            found.values.sortedBy { it.name }
        }

    /**
     * Fast unicast TCP/7000 scan across the local /24 subnet.
     * Works reliably even when dual-band routers (e.g. 5 GHz phone <-> 2.4 GHz cube)
     * drop UDP multicast (SSDP / mDNS) packets between radios.
     */
    private suspend fun discoverViaSubnetTcpScan(found: ConcurrentHashMap<String, DiscoveredCube>) {
        val localIps = detectAllLanAndHotspotIps()
        if (localIps.isEmpty()) return

        val targets = LinkedHashSet<String>()
        // Also check ARP table directly if accessible (instant for Hotspot clients on Android <= 9)
        for (arpIp in readArpIps()) {
            targets.add(arpIp)
        }
        for (localIp in localIps) {
            val parts = localIp.split(".")
            if (parts.size != 4) continue
            val prefix = "${parts[0]}.${parts[1]}.${parts[2]}."
            val ownLast = parts[3].toIntOrNull() ?: -1
            for (host in 1..254) {
                if (host != ownLast) targets.add("$prefix$host")
            }
        }

        val sem = Semaphore(48)
        coroutineScope {
            targets.map { ip ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        if (found.containsKey(ip)) return@withPermit
                        if (isPortOpen(ip, AIRPLAY_PORT, 350)) {
                            val cube = probeAirPlayHost(ip)
                            if (cube != null) {
                                found.putIfAbsent(ip, cube)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun readArpIps(): List<String> {
        val out = mutableListOf<String>()
        try {
            java.io.File("/proc/net/arp").takeIf { it.canRead() }?.forEachLine { line ->
                val ip = line.trim().substringBefore(' ')
                if (Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$").matches(ip)) {
                    out.add(ip)
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun probeAirPlayHost(ip: String): DiscoveredCube? {
        val info = httpGetSmall("http://$ip:$AIRPLAY_PORT/server-info", 900) ?: return null
        if (!info.contains("AirReceiver", ignoreCase = true) &&
            !info.contains("AppleTV", ignoreCase = true) &&
            !info.contains("deviceid", ignoreCase = true)
        ) {
            return null
        }

        // Try reading friendly name (e.g. CINEMOOD-076943) from DIAL XML on port 8008
        val dialXml = httpGetSmall("http://$ip:8008/ssdp/device-desc.xml", 600)
        val friendly = dialXml?.let { RE_FRIENDLY_NAME.find(it)?.groupValues?.get(1)?.trim() }
        val name = friendly?.takeIf { it.isNotBlank() } ?: "CINEMOOD ($ip)"
        val model = if (info.contains("AirReceiver", ignoreCase = true)) "AirReceiver" else "AirPlay"
        return DiscoveredCube(ip = ip, name = name, model = model)
    }

    private fun httpGetSmall(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AirPlay/211.3")
            }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun discoverViaSsdp(found: ConcurrentHashMap<String, DiscoveredCube>, timeoutMs: Long) {
        val msg = (
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: ssdp:all\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)

        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.reuseAddress = true
            sock.soTimeout = 700
            val group = InetAddress.getByName("239.255.255.250")
            val sendPacket = DatagramPacket(msg, msg.size, group, 1900)
            sock.send(sendPacket)
            sock.send(sendPacket)

            val buf = ByteArray(2048)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    val text = String(resp.data, 0, resp.length, Charsets.US_ASCII)
                    val lower = text.lowercase()
                    if (lower.contains("airreceiver") || lower.contains("cinemood") || lower.contains("dial")) {
                        val ip = resp.address.hostAddress ?: continue
                        if (!found.containsKey(ip) && isPortOpen(ip, AIRPLAY_PORT, 500)) {
                            val probed = probeAirPlayHost(ip)
                            found[ip] = probed ?: DiscoveredCube(
                                ip = ip,
                                name = if (lower.contains("cinemood")) "CINEMOOD ($ip)" else "AirReceiver ($ip)"
                            )
                        }
                    }
                } catch (_: Exception) {
                    // receive timeout slice
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverViaNsd(
        context: Context,
        found: ConcurrentHashMap<String, DiscoveredCube>,
        timeoutMs: Long
    ) {
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                try {
                    nsd.stopServiceDiscovery(this)
                } catch (_: Exception) {
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                try {
                    nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host ?: return
                            val ip = host.hostAddress ?: return
                            if (host is Inet4Address && isPortOpen(ip, AIRPLAY_PORT, 500)) {
                                found[ip] = DiscoveredCube(
                                    ip = ip,
                                    name = info.serviceName.ifBlank { "CINEMOOD" }
                                )
                            }
                        }
                    })
                } catch (_: Exception) {
                }
            }
        }

        try {
            nsd.discoverServices("_airplay._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
            delay(timeoutMs)
        } catch (_: Exception) {
        } finally {
            try {
                nsd.stopServiceDiscovery(listener)
            } catch (_: Exception) {
            }
        }
    }

    fun isPortOpen(ip: String, port: Int, timeoutMs: Int = 600): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns IPv4 addresses on Wi-Fi, Hotspot (AP), and Ethernet interfaces,
     * explicitly skipping cellular (rmnet/ccmni) and VPN (tun/wg) interfaces so
     * Hotspot + 4G/5G mode always scans the hotspot subnet (e.g. 192.168.43.x).
     */
    fun detectAllLanAndHotspotIps(): List<String> {
        val preferred = mutableListOf<String>()
        val fallback = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("v4-rmnet") ||
                    name.startsWith("ccmni") || name.startsWith("pdp") ||
                    name.startsWith("tun") || name.startsWith("ppp") ||
                    name.startsWith("wg") || name.startsWith("dummy")
                ) {
                    continue
                }
                val isWifiOrAp = name.startsWith("wlan") || name.startsWith("ap") ||
                    name.startsWith("swlan") || name.startsWith("softap") ||
                    name.startsWith("eth") || name.startsWith("p2p")

                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        if (isWifiOrAp) preferred.add(host) else fallback.add(host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return (preferred + fallback).distinct()
    }

    fun detectOwnLanIp(): String? = detectAllLanAndHotspotIps().firstOrNull()

    fun detectLocalIpForPeer(peerIp: String): String {
        try {
            DatagramSocket().use { s ->
                s.connect(InetAddress.getByName(peerIp), 9)
                val addr = s.localAddress
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress
                    if (!host.isNullOrBlank() && host != "0.0.0.0") {
                        return host
                    }
                }
            }
        } catch (_: Exception) {
        }
        return detectOwnLanIp() ?: "127.0.0.1"
    }
}
