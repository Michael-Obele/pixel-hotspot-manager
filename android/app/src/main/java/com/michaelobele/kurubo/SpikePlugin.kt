package com.michaelobele.kurubo

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import android.util.Log
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.io.FileDescriptor
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Throwaway spike harness (trials S2-S6 + M1b/M1c diagnostics). Ships nothing.
 * Read/reflection-list only, plus the S5 disconnect attempt behind DEBUG_TRIALS
 * (default OFF), tethering callback registration only (never start/stop), and the
 * single Shizuku-mediated `cat /proc/net/arp`. No hotspot/Wi-Fi toggles, no root.
 */
@CapacitorPlugin(name = "Spike")
class SpikePlugin : Plugin() {

    companion object {
        private const val TAG = "KuruboSpike"
        // S5 stays disarmed until the controller flips this for the trial.
        const val DEBUG_TRIALS = false
        private val MAC_REGEX = Regex("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")
    }

    private var softApCallbackProxy: Any? = null
    private var softApCallbackInterface: Class<*>? = null
    private var softApExecutor: ExecutorService? = null
    private val softApHandler = Handler(Looper.getMainLooper())
    private val softApAutoUnregister = Runnable { unregisterSoftApInternal("auto_after_20s") }

    private var tetheringManagerInstance: Any? = null
    private var tetheringCallbackProxy: Any? = null
    private var tetheringCallbackInterface: Class<*>? = null
    private var tetheringExecutor: ExecutorService? = null
    private val tetheringHandler = Handler(Looper.getMainLooper())
    private val tetheringAutoUnregister = Runnable { unregisterTetheringInternal("auto_after_20s") }

    private var shizukuService: ISpikeUserService? = null
    private var shizukuBindRequested = false

    @Volatile
    private var shizukuBindLatch = CountDownLatch(1)

    // Reset bind state (fresh latch + flag) so a later call can rebind after a
    // failed/timed-out first bind or a disconnect, instead of awaiting a spent latch.
    private fun resetShizukuBindState() {
        synchronized(this) {
            shizukuService = null
            shizukuBindRequested = false
            shizukuBindLatch = CountDownLatch(1)
        }
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            shizukuService = if (binder == null) null else ISpikeUserService.Stub.asInterface(binder)
            Log.i(TAG, "Shizuku user service connected: $name binder=${binder != null}")
            shizukuBindLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku user service disconnected: $name")
            resetShizukuBindState()
        }
    }

    private fun wifiManager(): WifiManager? =
        context.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private fun methodsNamed(cls: Class<*>, name: String): List<Method> =
        (cls.methods.asList() + cls.declaredMethods.asList())
            .distinctBy { it.toGenericString() }
            .filter { it.name == name }

    private fun signatureOf(m: Method): String =
        m.name + "(" + m.parameterTypes.joinToString(", ") { it.name } + ")" +
            " @ " + m.declaringClass.name

    private fun exactError(e: Throwable): String {
        val cause = if (e is InvocationTargetException) e.targetException ?: e else e
        return cause.javaClass.name + ": " + (cause.message ?: "(no message)")
    }

    // ---- S2: registerSoftApCallback by reflection only ----

    @PluginMethod
    fun trialSoftApCallback(call: PluginCall) {
        val ifaceNames = listOf(
            "android.net.wifi.WifiManager\$SoftApCallback",
            "android.net.wifi.SoftApCallback"
        )
        val iface = ifaceNames.firstNotNullOfOrNull { n ->
            runCatching { Class.forName(n) }.getOrNull()
        }
        if (iface == null) {
            val msg = "SoftApCallback interface class not found; tried: " + ifaceNames.joinToString(", ")
            Log.w(TAG, "trialSoftApCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg).put("methodTried", "none"))
            return
        }
        val wm = wifiManager()
        if (wm == null) {
            val msg = "WifiManager service unavailable"
            Log.w(TAG, "trialSoftApCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg).put("methodTried", "none"))
            return
        }
        val candidates = methodsNamed(wm.javaClass, "registerSoftApCallback")
            .filter { m -> m.parameterTypes.any { it == iface || it.isAssignableFrom(iface) } }
        val method = candidates.firstOrNull()
        if (method == null) {
            val all = methodsNamed(wm.javaClass, "registerSoftApCallback")
            val msg = "no registerSoftApCallback method accepting " + iface.name +
                "; declared/public registerSoftApCallback signatures: " +
                all.joinToString(" | ") { signatureOf(it) }.ifEmpty { "(none)" }
            Log.w(TAG, "trialSoftApCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg).put("methodTried", "none"))
            return
        }
        var executor: ExecutorService? = null
        try {
            unregisterSoftApInternal("before_re_register")
            val newExecutor = Executors.newSingleThreadExecutor()
            executor = newExecutor
            val executorLocal = newExecutor
            val handler = object : InvocationHandler {
                override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
                    val detail = m.name + "(" +
                        (args?.joinToString(", ") { a ->
                            when (a) {
                                null -> "null"
                                is List<*> -> a.joinToString(prefix = "[", postfix = "]") { it.toString() }
                                else -> a.toString()
                            }
                        } ?: "") + ")"
                    Log.i(TAG, "SoftApCallback event: $detail")
                    try {
                        notifyListeners(
                            "softApCallbackEvent",
                            JSObject().put("method", m.name).put("detail", detail)
                                .put("at", System.currentTimeMillis())
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "notifyListeners failed: ${exactError(e)}")
                    }
                    return when (m.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> null
                    }
                }
            }
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), handler)
            val args = arrayOfNulls<Any>(method.parameterCount)
            var unsupported: String? = null
            for ((i, pt) in method.parameterTypes.withIndex()) {
                args[i] = when {
                    pt == iface || pt.isAssignableFrom(iface) -> proxy
                    Executor::class.java.isAssignableFrom(pt) -> executorLocal
                    pt == Handler::class.java -> softApHandler
                    else -> { unsupported = pt.name; null }
                }
            }
            if (unsupported != null) {
                executorLocal.shutdown()
                executor = null
                val msg = "unsupported parameter type $unsupported in ${signatureOf(method)}"
                Log.w(TAG, "trialSoftApCallback refused: $msg")
                call.resolve(JSObject().put("result", "refused").put("error", msg)
                    .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name))
                return
            }
            method.isAccessible = true
            method.invoke(wm, *args)
            softApCallbackProxy = proxy
            softApCallbackInterface = iface
            softApExecutor = executorLocal
            softApHandler.removeCallbacks(softApAutoUnregister)
            softApHandler.postDelayed(softApAutoUnregister, 20_000L)
            Log.i(TAG, "trialSoftApCallback registered via ${signatureOf(method)}")
            call.resolve(JSObject().put("result", "registered")
                .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name)
                .put("detail", "Auto-unregisters after 20s or on trialSoftApUnregister; events go to logcat tag KuruboSpike and softApCallbackEvent listeners."))
        } catch (e: Exception) {
            // Registration failed: shut down the executor created for this attempt
            // unless it was stored as the live callback executor.
            if (executor != null && softApExecutor !== executor) {
                executor?.shutdown()
                executor = null
            }
            val msg = exactError(e)
            Log.w(TAG, "trialSoftApCallback refused: $msg via ${signatureOf(method)}")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name))
        }
    }

    @PluginMethod
    fun trialSoftApUnregister(call: PluginCall) {
        val result = unregisterSoftApInternal("explicit_trialSoftApUnregister")
        call.resolve(result)
    }

    private fun unregisterSoftApInternal(reason: String): JSObject {
        softApHandler.removeCallbacks(softApAutoUnregister)
        val proxy = softApCallbackProxy
        val executor = softApExecutor
        if (proxy == null) {
            softApExecutor = null
            return JSObject().put("result", "not_registered").put("detail", "reason=$reason")
        }
        val wm = wifiManager()
        var outcome = "attempted"
        var errorText: String? = null
        if (wm == null) {
            errorText = "WifiManager service unavailable"
        } else {
            val cands = methodsNamed(wm.javaClass, "unregisterSoftApCallback")
                .filter { m -> m.parameterTypes.any { p ->
                    p == softApCallbackInterface || (softApCallbackInterface != null && p.isAssignableFrom(softApCallbackInterface!!))
                } }
            val m = cands.firstOrNull()
            if (m == null) {
                errorText = "no unregisterSoftApCallback method accepting the callback"
            } else {
                try {
                    m.isAccessible = true
                    val a = m.parameterTypes.map { p ->
                        if (softApCallbackInterface != null && p.isAssignableFrom(softApCallbackInterface!!)) proxy else null
                    }.toTypedArray()
                    m.invoke(wm, *a)
                    outcome = "unregistered via " + signatureOf(m)
                } catch (e: Exception) {
                    errorText = exactError(e)
                }
            }
        }
        softApCallbackProxy = null
        softApCallbackInterface = null
        softApExecutor = null
        executor?.shutdown()
        Log.i(TAG, "trialSoftApUnregister ($reason): $outcome error=$errorText")
        val out = JSObject().put("result", if (errorText == null) outcome else "refused")
            .put("detail", "reason=$reason")
        if (errorText != null) out.put("error", errorText)
        return out
    }

    // ---- S3: /proc/net/arp read ----

    private data class ArpEntry(val ip: String, val mac: String, val iface: String)

    private fun readArpEntries(): List<ArpEntry> {
        val text = File("/proc/net/arp").readText()
        return text.lineSequence().drop(1).filter { it.isNotBlank() }.mapNotNull { line ->
            val t = line.trim().split(Regex("\\s+"))
            if (t.size >= 6) ArpEntry(t[0], t[3].lowercase(), t[5]) else null
        }.toList()
    }

    private fun arpEntriesJson(entries: List<ArpEntry>): JSArray {
        val arr = JSArray()
        for (e in entries) {
            arr.put(JSObject().put("ip", e.ip).put("mac", e.mac).put("interface", e.iface))
        }
        return arr
    }

    @PluginMethod
    fun trialArpRead(call: PluginCall) {
        try {
            val entries = readArpEntries()
            Log.i(TAG, "trialArpRead: ${entries.size} entries $entries")
            call.resolve(JSObject().put("result", "ok").put("count", entries.size)
                .put("entries", arpEntriesJson(entries)))
        } catch (e: Exception) {
            val msg = exactError(e)
            Log.w(TAG, "trialArpRead refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("count", 0).put("entries", JSArray()))
        }
    }

    // ---- S4: /24 ping sweep ----

    private data class OwnAddress(val ip: String?, val source: String, val candidates: List<String>)

    private fun deriveOwnApAddress(): OwnAddress {
        val candidates = mutableListOf<String>()
        var best: Pair<String, Int>? = null
        var bestSource: String? = null
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val lp = cm.getLinkProperties(network) ?: continue
                    val caps = cm.getNetworkCapabilities(network)
                    val iface = runCatching { lp.interfaceName }.getOrNull() ?: "?"
                    val ip = lp.linkAddresses.mapNotNull { la ->
                        (la.address as? Inet4Address)?.takeIf { !it.isLoopbackAddress() }?.hostAddress
                    }.firstOrNull() ?: continue
                    var score = 0
                    val low = iface.lowercase()
                    if (low.contains("swlan")) score += 100
                    if (low.contains("ap")) score += 50
                    if (low.contains("wlan")) score += 20
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) score += 30
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) score -= 100
                    val rejected = score <= 0
                    candidates.add("$ip on $iface (score=$score, source=linkProperties" +
                        if (rejected) ", rejected: score <= 0)" else ")")
                    Log.i(TAG, "LinkProperties candidate: $ip on $iface score=$score rejected=$rejected")
                    if (!rejected && (best == null || score > best!!.second)) {
                        best = ip to score; bestSource = "linkProperties:$iface"
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "LinkProperties derivation failed: ${exactError(e)}")
        }
        if (best != null) return OwnAddress(best!!.first, bestSource ?: "linkProperties", candidates)
        // Second: DHCP gateway reading, by reflection (public surface varies by SDK).
        try {
            val wm = wifiManager()
            val dhcpGetter = wm?.javaClass?.methods?.firstOrNull { it.name == "getDhcpInfo" }
            val dhcp = dhcpGetter?.invoke(wm)
            val gatewayField = dhcp?.javaClass?.getDeclaredField("gateway")
            if (gatewayField != null) {
                gatewayField.isAccessible = true
                val v = gatewayField.getInt(dhcp)
                val ip = "${v and 0xff}.${(v shr 8) and 0xff}.${(v shr 16) and 0xff}.${(v shr 24) and 0xff}"
                if (ip.startsWith("0.")) {
                    // 0.0.0.0 and any 0.x /24 are not a SoftAP address; fall through to subnet_unknown.
                    candidates.add("$ip (source=dhcpGateway, rejected: 0.x gateway)")
                    Log.w(TAG, "DHCP gateway candidate rejected: $ip")
                } else {
                    candidates.add("$ip (source=dhcpGateway)")
                    return OwnAddress(ip, "dhcpGateway", candidates)
                }
            }
            candidates.add("dhcp gateway not readable (no getDhcpInfo/gateway)")
        } catch (e: Exception) {
            candidates.add("dhcp gateway read failed: ${exactError(e)}")
            Log.w(TAG, "DHCP gateway derivation failed: ${exactError(e)}")
        }
        return OwnAddress(null, "subnet_unknown", candidates)
    }

    @PluginMethod
    fun trialSweep(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val started = System.currentTimeMillis()
            val own = deriveOwnApAddress()
            val ownIp = own.ip
            if (ownIp == null) {
                Log.w(TAG, "trialSweep: subnet_unknown")
                call.resolve(JSObject().put("result", "refused").put("error", "subnet_unknown: no SoftAP address from LinkProperties or DHCP gateway")
                    .put("candidates", JSArray(own.candidates))
                    .put("responders", JSArray()))
                return@launch
            }
            val prefix = ownIp.substringBeforeLast(".")
            val ownHost = ownIp.substringAfterLast(".").toIntOrNull()
            val jobs = (1..254).filter { it != ownHost }.map { host ->
                async {
                    val ip = "$prefix.$host"
                    val ok = try {
                        withTimeoutOrNull(300L) { InetAddress.getByName(ip).isReachable(300) } ?: false
                    } catch (e: Exception) { false }
                    if (ok) ip else null
                }
            }
            val responders = jobs.awaitAll().filterNotNull().sorted()
            val duration = System.currentTimeMillis() - started
            val arpByIp = try { readArpEntries().associateBy { it.ip } } catch (e: Exception) {
                Log.w(TAG, "trialSweep ARP readback failed: ${exactError(e)}"); emptyMap()
            }
            val arr = JSArray()
            for (ip in responders) {
                val a = arpByIp[ip]
                arr.put(JSObject().put("ip", ip)
                    .put("mac", a?.mac ?: "unknown")
                    .put("interface", a?.iface ?: "unknown"))
            }
            Log.i(TAG, "trialSweep: own=$ownIp source=${own.source} responders=$responders in ${duration}ms")
            call.resolve(JSObject().put("result", "ok")
                .put("ownApAddress", ownIp).put("subnet", "$prefix.0/24").put("source", own.source)
                .put("candidates", JSArray(own.candidates))
                .put("sweepDurationMs", duration)
                .put("responders", arr))
        }
    }

    // ---- S4b: TCP-connect sweep (refused still proves a live host) ----

    @PluginMethod
    fun trialConnectSweep(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val started = System.currentTimeMillis()
            val own = deriveOwnApAddress()
            val ownIp = own.ip
            if (ownIp == null) {
                Log.w(TAG, "trialConnectSweep: subnet_unknown")
                call.resolve(JSObject().put("result", "refused")
                    .put("error", "subnet_unknown: no SoftAP address from LinkProperties or DHCP gateway")
                    .put("candidates", JSArray(own.candidates))
                    .put("responders", JSArray())
                    .put("probedCount", 0))
                return@launch
            }
            val prefix = ownIp.substringBeforeLast(".")
            val ownHost = ownIp.substringAfterLast(".").toIntOrNull()
            val ports = listOf(443, 80, 53)
            val hosts = (1..254).filter { it != ownHost }
            val probed = hosts.map { host ->
                async {
                    val ip = "$prefix.$host"
                    val portStates = linkedMapOf<Int, String>()
                    for (port in ports) {
                        portStates[port] = try {
                            Socket().use { s ->
                                s.connect(InetSocketAddress(ip, port), 250)
                                "connected"
                            }
                        } catch (e: ConnectException) {
                            val text = (e.message ?: "") + " " + (e.cause?.message ?: "")
                            if (text.contains("refused", ignoreCase = true)) "refused" else "timeout"
                        } catch (e: SocketTimeoutException) {
                            "timeout"
                        } catch (e: Exception) {
                            "timeout"
                        }
                    }
                    val state = when {
                        portStates.values.contains("connected") -> "connected"
                        portStates.values.contains("refused") -> "refused"
                        else -> "timeout"
                    }
                    Triple(ip, state, portStates)
                }
            }.awaitAll()
            val duration = System.currentTimeMillis() - started
            val arr = JSArray()
            for ((ip, state, portStates) in probed) {
                if (state == "timeout") continue
                val portsObj = JSObject()
                for ((port, portState) in portStates) portsObj.put(port.toString(), portState)
                arr.put(JSObject().put("ip", ip).put("state", state).put("ports", portsObj))
                Log.i(TAG, "trialConnectSweep responder: $ip $state $portStates")
            }
            Log.i(TAG, "trialConnectSweep: own=$ownIp source=${own.source} probed=${hosts.size} in ${duration}ms")
            call.resolve(JSObject().put("result", "ok")
                .put("ownApAddress", ownIp).put("subnet", "$prefix.0/24").put("source", own.source)
                .put("candidates", JSArray(own.candidates))
                .put("sweepDurationMs", duration)
                .put("responders", arr)
                .put("probedCount", hosts.size))
        }
    }

    // ---- S4c: NETLINK_ROUTE neighbour dump ----

    private fun reflectiveNetlinkAddress(): SocketAddress {
        val names = listOf("android.system.NetlinkSocketAddress", "android.net.NetlinkSocketAddress")
        var lastError: Exception? = null
        for (name in names) {
            try {
                val cls = Class.forName(name)
                val ctor = cls.getConstructor(Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                return ctor.newInstance(0, 0) as SocketAddress
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IllegalStateException(
            "NetlinkSocketAddress not constructible by reflection: ${exactError(lastError ?: IllegalStateException("unknown"))}"
        )
    }

    private fun nudStateName(state: Int): String = when (state) {
        0x01 -> "incomplete"
        0x02 -> "reachable"
        0x04 -> "stale"
        0x08 -> "delay"
        0x10 -> "probe"
        0x20 -> "failed"
        0x40 -> "noarp"
        0x80 -> "permanent"
        else -> "state_$state"
    }

    @PluginMethod
    fun trialNeighNetlink(call: PluginCall) {
        val own = deriveOwnApAddress()
        val ifaceName = own.source.removePrefix("linkProperties:")
            .takeIf { own.source.startsWith("linkProperties:") }
        val ifIndexByName = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.associate { iface -> iface.index to iface.name } ?: emptyMap()
        }.getOrDefault(emptyMap())
        val targetIndex = ifIndexByName.entries.firstOrNull { it.value == ifaceName }?.key ?: 0
        val filteredTo = if (targetIndex != 0) (ifaceName ?: "ifindex=$targetIndex") else "all_interfaces"

        var fd: FileDescriptor? = null
        val result: JSObject = try {
            val socketFd = Os.socket(OsConstants.AF_NETLINK, OsConstants.SOCK_RAW, OsConstants.NETLINK_ROUTE)
            fd = socketFd
            // Not best-effort: without SO_RCVTIMEO a recv can block past the deadline,
            // so a failure here throws into the refused path with exact errno text.
            Os.setsockoptTimeval(
                socketFd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO,
                StructTimeval.fromMillis(3000)
            )
            val sockaddr = reflectiveNetlinkAddress()
            Os.bind(socketFd, sockaddr)
            Log.i(TAG, "trialNeighNetlink: socket bound, requesting RTM_GETNEIGH filteredTo=$filteredTo index=$targetIndex")

            // nlmsghdr (16) + ndmsg (16): RTM_GETNEIGH=30, flags NLM_F_REQUEST|NLM_F_DUMP=0x301.
            // struct ndmsg is 16 bytes: family u8, pad u8, type u16, ifindex s32, state u16,
            // flags u16, greycache u8, pad2 u8 (14 bytes of fields + 2 tail alignment bytes).
            val request = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder())
            request.putInt(32)
            request.putShort(30)
            request.putShort(0x301)
            request.putInt(1)
            request.putInt(0)
            request.put(OsConstants.AF_INET.toByte()) // ndm_family
            request.put(0) // ndm_pad
            request.putShort(0) // ndm_type
            request.putInt(targetIndex) // ndm_ifindex (0 = all interfaces)
            request.putShort(0) // ndm_state
            request.putShort(0) // ndm_flags
            request.put(0) // ndm_greycache
            request.put(0) // ndm_pad2
            request.putShort(0) // tail alignment padding to 16-byte ndmsg
            request.flip()
            Os.sendto(socketFd, request.array(), 0, request.remaining(), 0, sockaddr)

            val entries = mutableListOf<JSObject>()
            var rawMessages = 0
            var kernelError: String? = null
            var done = false
            var iterations = 0
            val deadline = System.currentTimeMillis() + 4000
            val buffer = ByteBuffer.allocate(65536)
            while (!done && iterations < 32 && System.currentTimeMillis() < deadline) {
                iterations++
                buffer.clear()
                val n = Os.recvfrom(socketFd, buffer, 0, null)
                if (n <= 0) break
                val data = buffer.array()
                var offset = 0
                while (offset + 16 <= n) {
                    // Slice so absolute indexes are relative to this message, not the datagram start.
                    val view = ByteBuffer.wrap(data).slice(offset, n - offset).order(ByteOrder.nativeOrder())
                    val msgLen = view.getInt(0)
                    val msgType = view.getShort(4).toInt()
                    if (msgLen < 16) break
                    rawMessages++
                    when (msgType) {
                        2 -> { // NLMSG_ERROR: payload is nlmsgerr { int error; ... } (kernel refusal)
                            val errno = if (msgLen >= 20) view.getInt(16) else -1
                            val errnoName = when (errno) {
                                -1 -> "EPERM"
                                -13 -> "EACCES"
                                -22 -> "EINVAL"
                                -2 -> "ENOENT"
                                -95 -> "EOPNOTSUPP"
                                else -> "errno_$errno"
                            }
                            kernelError = "NLMSG_ERROR errno=$errno ($errnoName)"
                            Log.w(TAG, "trialNeighNetlink refused: $kernelError")
                            done = true
                        }
                        3 -> done = true // NLMSG_DONE
                        30 -> { // RTM_NEWNEIGH: ndmsg (16 bytes) at +16, attributes at +32
                            val ifIndex = view.getInt(16 + 4)
                            val state = view.get(16 + 8).toInt() and 0xff
                            var ip: String? = null
                            var mac: String? = null
                            var attrIndex = ifIndex
                            var aoff = 32
                            val msgEnd = minOf(msgLen, n - offset)
                            while (aoff + 4 <= msgEnd) {
                                val rtaLen = view.getShort(aoff).toInt() and 0xffff
                                val rtaType = view.getShort(aoff + 2).toInt() and 0xffff
                                if (rtaLen < 4) break
                                val payloadLen = rtaLen - 4
                                when (rtaType) {
                                    1 -> if (payloadLen >= 4) { // NDA_DST
                                        ip = (0..3).joinToString(".") {
                                            (view.get(aoff + 4 + it).toInt() and 0xff).toString()
                                        }
                                    }
                                    2 -> if (payloadLen >= 6) { // NDA_LLADDR
                                        mac = (0 until 6).joinToString(":") {
                                            "%02x".format(view.get(aoff + 4 + it).toInt() and 0xff)
                                        }
                                    }
                                    3 -> if (payloadLen >= 4) attrIndex = view.getInt(aoff + 4) // NDA_IFINDEX
                                }
                                aoff += (rtaLen + 3) and -4
                            }
                            if (ip != null) {
                                val iface = ifIndexByName[attrIndex] ?: "ifindex=$attrIndex"
                                entries.add(
                                    JSObject().put("ip", ip)
                                        .put("mac", mac ?: "unknown")
                                        .put("interface", iface)
                                        .put("state", nudStateName(state))
                                )
                                Log.i(TAG, "trialNeighNetlink entry: $ip ${mac ?: "unknown"} on $iface ${nudStateName(state)}")
                            }
                        }
                        else -> Log.i(TAG, "trialNeighNetlink skipping msgType=$msgType len=$msgLen")
                    }
                    if (kernelError != null) break
                    offset += (msgLen + 3) and -4
                }
            }
            if (kernelError != null) {
                // Kernel refusal surfaces as refused, keeping any entries parsed before it.
                JSObject().put("result", "refused").put("error", kernelError)
                    .put("entries", JSArray(entries))
                    .put("count", entries.size)
                    .put("rawCount", rawMessages)
                    .put("filteredTo", filteredTo)
                    .put("interfaceIndex", targetIndex)
            } else {
                JSObject().put("result", "ok")
                    .put("entries", JSArray(entries))
                    .put("count", entries.size)
                    .put("rawCount", rawMessages)
                    .put("filteredTo", filteredTo)
                    .put("interfaceIndex", targetIndex)
            }
        } catch (e: ErrnoException) {
            val msg = exactError(e) + " errno=" + e.errno
            Log.w(TAG, "trialNeighNetlink refused: $msg")
            JSObject().put("result", "refused").put("error", msg)
                .put("entries", JSArray()).put("count", 0).put("rawCount", 0)
                .put("filteredTo", filteredTo).put("interfaceIndex", targetIndex)
        } catch (e: Exception) {
            val msg = exactError(e)
            Log.w(TAG, "trialNeighNetlink refused: $msg")
            JSObject().put("result", "refused").put("error", msg)
                .put("entries", JSArray()).put("count", 0).put("rawCount", 0)
                .put("filteredTo", filteredTo).put("interfaceIndex", targetIndex)
        } finally {
            fd?.let { runCatching { Os.close(it) } }
            fd = null
        }
        call.resolve(result)
    }

    // ---- M1c diagnostics: connect-one, tethering callback, Shizuku ARP ----

    private fun isIpv4Literal(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        return parts.all { p -> p.length in 1..3 && p.all { it.isDigit() } && p.toInt() in 0..255 }
    }

    @PluginMethod
    fun trialConnectOne(call: PluginCall) {
        val ip = call.getString("ip")?.trim()
        val port = call.getInt("port")
        fun invalid(reason: String): JSObject =
            JSObject().put("ip", ip ?: "").put("port", port ?: 0)
                .put("state", "invalid_argument").put("error", reason)
        if (ip.isNullOrEmpty()) {
            call.resolve(invalid("missing ip: an explicit IPv4 literal argument is required, no default exists"))
            return
        }
        if (!isIpv4Literal(ip)) {
            call.resolve(invalid("ip is not an IPv4 literal: $ip"))
            return
        }
        if (port == null) {
            call.resolve(invalid("missing port: an explicit port argument is required, no default exists"))
            return
        }
        if (port !in 1..65535) {
            call.resolve(invalid("port out of range 1..65535: $port"))
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val result = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(ip, port), 1500)
                    JSObject().put("ip", ip).put("port", port).put("state", "connected").put("error", "")
                }
            } catch (e: ConnectException) {
                val text = (e.message ?: "") + " " + (e.cause?.message ?: "")
                val state = if (text.contains("refused", ignoreCase = true)) "refused" else e.javaClass.simpleName
                Log.w(TAG, "trialConnectOne $ip:$port -> $state: ${exactError(e)}")
                JSObject().put("ip", ip).put("port", port).put("state", state).put("error", exactError(e))
            } catch (e: Exception) {
                Log.w(TAG, "trialConnectOne $ip:$port -> ${e.javaClass.simpleName}: ${exactError(e)}")
                JSObject().put("ip", ip).put("port", port)
                    .put("state", e.javaClass.simpleName).put("error", exactError(e))
            }
            call.resolve(result)
        }
    }

    // ---- M1d: sockets bound to the tethering Network ----

    private data class BoundNetwork(
        val network: Network,
        val name: String,
        val score: Int,
        val localAddresses: List<String>,
        val transports: List<String>
    )

    private data class BoundSelection(
        val best: BoundNetwork?,
        val candidates: List<BoundNetwork>,
        val own: OwnAddress
    )

    private fun networksJson(candidates: List<BoundNetwork>): JSArray {
        val arr = JSArray()
        for (c in candidates) {
            arr.put(
                JSObject().put("name", c.name).put("score", c.score)
                    .put("localAddresses", JSArray(c.localAddresses))
                    .put("transports", JSArray(c.transports))
            )
        }
        return arr
    }

    private fun selectBoundNetwork(): BoundSelection {
        val own = deriveOwnApAddress()
        val ownIp = own.ip
        val ownIface = own.source.removePrefix("linkProperties:")
            .takeIf { own.source.startsWith("linkProperties:") }
        val scored = mutableListOf<BoundNetwork>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val lp = cm.getLinkProperties(network) ?: continue
                    val caps = cm.getNetworkCapabilities(network)
                    val ifaceNames = listOfNotNull(runCatching { lp.interfaceName }.getOrNull())
                    val localAddresses = lp.linkAddresses.mapNotNull { la ->
                        (la.address as? Inet4Address)?.takeIf { !it.isLoopbackAddress() }?.hostAddress
                    }
                    var score = 0
                    if (ownIp != null && localAddresses.contains(ownIp)) score += 100
                    if (ifaceNames.any { it.contains("ap", ignoreCase = true) || it == ownIface }) score += 10
                    val transportNames = mutableListOf<String>()
                    if (caps != null) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transportNames.add("CELLULAR")
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transportNames.add("WIFI")
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transportNames.add("ETHERNET")
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transportNames.add("VPN")
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transportNames.add("BLUETOOTH")
                    }
                    val candidate = BoundNetwork(
                        network, ifaceNames.joinToString(","), score, localAddresses, transportNames
                    )
                    scored.add(candidate)
                    Log.i(TAG, "BoundNetwork candidate: name=${candidate.name} score=$score " +
                        "local=$localAddresses transports=$transportNames")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "selectBoundNetwork failed: ${exactError(e)}")
        }
        val best = scored.maxByOrNull { it.score }?.takeIf { it.score > 0 }
        return BoundSelection(best, scored, own)
    }

    @PluginMethod
    fun trialBoundConnect(call: PluginCall) {
        val ip = call.getString("ip")?.trim()
        val port = call.getInt("port")
        fun invalid(reason: String): JSObject =
            JSObject().put("ip", ip ?: "").put("port", port ?: 0)
                .put("state", "invalid_argument").put("error", reason)
        if (ip.isNullOrEmpty()) {
            call.resolve(invalid("missing ip: an explicit IPv4 literal argument is required, no default exists"))
            return
        }
        if (!isIpv4Literal(ip)) {
            call.resolve(invalid("ip is not an IPv4 literal: $ip"))
            return
        }
        if (port == null) {
            call.resolve(invalid("missing port: an explicit port argument is required, no default exists"))
            return
        }
        if (port !in 1..65535) {
            call.resolve(invalid("port out of range 1..65535: $port"))
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val selection = selectBoundNetwork()
            val best = selection.best
            if (best == null) {
                val msg = "no_tethering_network: best candidate score <= 0 (ownApAddress=${selection.own.ip})"
                Log.w(TAG, "trialBoundConnect: $msg")
                call.resolve(
                    JSObject().put("ip", ip).put("port", port)
                        .put("state", "no_tethering_network").put("result", "no_tethering_network")
                        .put("error", msg)
                        .put("networks", networksJson(selection.candidates))
                )
                return@launch
            }
            val networkObj = JSObject().put("name", best.name).put("score", best.score)
            val result = try {
                best.network.socketFactory.createSocket().use { s ->
                    val boundLocal = runCatching { s.localSocketAddress?.toString() }.getOrNull() ?: "unknown"
                    s.connect(InetSocketAddress(ip, port), 1500)
                    val localAfter = runCatching { s.localSocketAddress?.toString() }.getOrNull() ?: boundLocal
                    Log.i(TAG, "trialBoundConnect $ip:$port connected via ${best.name} local=$localAfter")
                    JSObject().put("ip", ip).put("port", port).put("state", "connected")
                        .put("network", networkObj).put("error", "")
                        .put("networks", networksJson(selection.candidates))
                }
            } catch (e: ConnectException) {
                val text = (e.message ?: "") + " " + (e.cause?.message ?: "")
                val state = if (text.contains("refused", ignoreCase = true)) "refused" else e.javaClass.simpleName
                Log.w(TAG, "trialBoundConnect $ip:$port via ${best.name} -> $state: ${exactError(e)}")
                JSObject().put("ip", ip).put("port", port).put("state", state)
                    .put("network", networkObj).put("error", exactError(e))
                    .put("networks", networksJson(selection.candidates))
            } catch (e: Exception) {
                Log.w(TAG, "trialBoundConnect $ip:$port via ${best.name} -> ${e.javaClass.simpleName}: ${exactError(e)}")
                JSObject().put("ip", ip).put("port", port)
                    .put("state", e.javaClass.simpleName)
                    .put("network", networkObj).put("error", exactError(e))
                    .put("networks", networksJson(selection.candidates))
            }
            call.resolve(result)
        }
    }

    @PluginMethod
    fun trialBoundConnectSweep(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val started = System.currentTimeMillis()
            val selection = selectBoundNetwork()
            val best = selection.best
            val ownIp = selection.own.ip
            if (best == null || ownIp == null) {
                val msg = "no_tethering_network: best score=${best?.score ?: 0} ownApAddress=$ownIp"
                Log.w(TAG, "trialBoundConnectSweep: $msg")
                call.resolve(
                    JSObject().put("result", "no_tethering_network").put("error", msg)
                        .put("candidates", JSArray(selection.own.candidates))
                        .put("networks", networksJson(selection.candidates))
                        .put("responders", JSArray())
                        .put("probedCount", 0)
                )
                return@launch
            }
            val prefix = ownIp.substringBeforeLast(".")
            val ownHost = ownIp.substringAfterLast(".").toIntOrNull()
            val ports = listOf(443, 80, 53)
            val hosts = (1..254).filter { it != ownHost }
            val factory = best.network.socketFactory
            val probed = hosts.map { host ->
                async {
                    val ip = "$prefix.$host"
                    val portStates = linkedMapOf<Int, String>()
                    for (port in ports) {
                        portStates[port] = try {
                            factory.createSocket().use { s ->
                                s.connect(InetSocketAddress(ip, port), 800)
                                "connected"
                            }
                        } catch (e: ConnectException) {
                            val text = (e.message ?: "") + " " + (e.cause?.message ?: "")
                            if (text.contains("refused", ignoreCase = true)) "refused" else "timeout"
                        } catch (e: SocketTimeoutException) {
                            "timeout"
                        } catch (e: Exception) {
                            "timeout"
                        }
                    }
                    val state = when {
                        portStates.values.contains("connected") -> "connected"
                        portStates.values.contains("refused") -> "refused"
                        else -> "timeout"
                    }
                    Triple(ip, state, portStates)
                }
            }.awaitAll()
            val duration = System.currentTimeMillis() - started
            val arr = JSArray()
            for ((ip, state, portStates) in probed) {
                if (state == "timeout") continue
                val portsObj = JSObject()
                for ((port, portState) in portStates) portsObj.put(port.toString(), portState)
                arr.put(JSObject().put("ip", ip).put("state", state).put("ports", portsObj))
                Log.i(TAG, "trialBoundConnectSweep responder: $ip $state $portStates")
            }
            Log.i(TAG, "trialBoundConnectSweep: own=$ownIp via ${best.name} score=${best.score} probed=${hosts.size} in ${duration}ms")
            call.resolve(
                JSObject().put("result", "ok")
                    .put("ownApAddress", ownIp).put("subnet", "$prefix.0/24").put("source", selection.own.source)
                    .put("candidates", JSArray(selection.own.candidates))
                    .put("network", JSObject().put("name", best.name).put("score", best.score))
                    .put("networks", networksJson(selection.candidates))
                    .put("sweepDurationMs", duration)
                    .put("responders", arr)
                    .put("probedCount", hosts.size)
            )
        }
    }

    private fun locateTetheringManager(): Any? {
        // TETHERING_SERVICE string first, then the TetheringManager class.
        val byName = runCatching { context.getSystemService("tethering") }.getOrNull()
        if (byName != null) return byName
        val cls = runCatching { Class.forName("android.net.TetheringManager") }.getOrNull() ?: return null
        return runCatching { context.getSystemService(cls) }.getOrNull()
    }

    @PluginMethod
    fun trialTetheringCallback(call: PluginCall) {
        val ifaceName = "android.net.TetheringManager\$TetheringEventCallback"
        val signaturesTried = mutableListOf<String>()
        val iface = runCatching { Class.forName(ifaceName) }.getOrNull()
        if (iface == null) {
            val msg = "TetheringEventCallback interface class not found: $ifaceName"
            Log.w(TAG, "trialTetheringCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("signaturesTried", JSArray(signaturesTried)).put("methodTried", "none"))
            return
        }
        val manager = locateTetheringManager()
        if (manager == null) {
            val msg = "TetheringManager service unavailable (getSystemService \"tethering\" / TetheringManager class)"
            Log.w(TAG, "trialTetheringCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("signaturesTried", JSArray(signaturesTried)).put("methodTried", "none")
                .put("interfaceClass", iface.name))
            return
        }
        val named = methodsNamed(manager.javaClass, "registerTetheringEventCallback")
        signaturesTried.addAll(named.map { signatureOf(it) })
        val method = named.firstOrNull { m ->
            m.parameterTypes.any { it == iface || it.isAssignableFrom(iface) }
        }
        if (method == null) {
            val msg = "no registerTetheringEventCallback method accepting " + iface.name +
                "; signatures found: " + signaturesTried.joinToString(" | ").ifEmpty { "(none)" }
            Log.w(TAG, "trialTetheringCallback refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("signaturesTried", JSArray(signaturesTried)).put("methodTried", "none")
                .put("interfaceClass", iface.name))
            return
        }
        var executor: ExecutorService? = null
        try {
            unregisterTetheringInternal("before_re_register")
            val newExecutor = Executors.newSingleThreadExecutor()
            executor = newExecutor
            val handler = object : InvocationHandler {
                override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
                    val detail = m.name + "(" +
                        (args?.joinToString(", ") { a ->
                            when (a) {
                                null -> "null"
                                is List<*> -> a.joinToString(prefix = "[", postfix = "]") { it.toString() }
                                else -> a.toString()
                            }
                        } ?: "") + ")"
                    Log.i(TAG, "TetheringEventCallback event: $detail")
                    try {
                        notifyListeners(
                            "tetheringEvent",
                            JSObject().put("method", m.name).put("detail", detail)
                                .put("at", System.currentTimeMillis())
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "notifyListeners tetheringEvent failed: ${exactError(e)}")
                    }
                    return when (m.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        java.lang.Long.TYPE -> 0L
                        else -> null
                    }
                }
            }
            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), handler)
            val args = arrayOfNulls<Any>(method.parameterCount)
            var unsupported: String? = null
            for ((i, pt) in method.parameterTypes.withIndex()) {
                args[i] = when {
                    pt == iface || pt.isAssignableFrom(iface) -> proxy
                    Executor::class.java.isAssignableFrom(pt) -> newExecutor
                    pt == Handler::class.java -> tetheringHandler
                    else -> { unsupported = pt.name; null }
                }
            }
            if (unsupported != null) {
                newExecutor.shutdown()
                executor = null
                val msg = "unsupported parameter type $unsupported in ${signatureOf(method)}"
                Log.w(TAG, "trialTetheringCallback refused: $msg")
                call.resolve(JSObject().put("result", "refused").put("error", msg)
                    .put("signaturesTried", JSArray(signaturesTried))
                    .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name))
                return
            }
            method.isAccessible = true
            method.invoke(manager, *args)
            tetheringManagerInstance = manager
            tetheringCallbackProxy = proxy
            tetheringCallbackInterface = iface
            tetheringExecutor = newExecutor
            tetheringHandler.removeCallbacks(tetheringAutoUnregister)
            tetheringHandler.postDelayed(tetheringAutoUnregister, 20_000L)
            Log.i(TAG, "trialTetheringCallback registered via ${signatureOf(method)}")
            call.resolve(JSObject().put("result", "registered")
                .put("signaturesTried", JSArray(signaturesTried))
                .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name)
                .put("detail", "Auto-unregisters after 20s or on trialTetheringUnregister; events go to logcat tag KuruboSpike and tetheringEvent listeners."))
        } catch (e: Exception) {
            if (executor != null && tetheringExecutor !== executor) {
                executor?.shutdown()
                executor = null
            }
            val msg = exactError(e)
            Log.w(TAG, "trialTetheringCallback refused: $msg via ${signatureOf(method)}")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("signaturesTried", JSArray(signaturesTried))
                .put("methodTried", signatureOf(method)).put("interfaceClass", iface.name))
        }
    }

    @PluginMethod
    fun trialTetheringUnregister(call: PluginCall) {
        call.resolve(unregisterTetheringInternal("explicit_trialTetheringUnregister"))
    }

    private fun unregisterTetheringInternal(reason: String): JSObject {
        tetheringHandler.removeCallbacks(tetheringAutoUnregister)
        val proxy = tetheringCallbackProxy
        val manager = tetheringManagerInstance
        val executor = tetheringExecutor
        if (proxy == null || manager == null) {
            tetheringExecutor = null
            tetheringManagerInstance = null
            return JSObject().put("result", "not_registered").put("detail", "reason=$reason")
        }
        var outcome = "attempted"
        var errorText: String? = null
        val iface = tetheringCallbackInterface
        val cands = methodsNamed(manager.javaClass, "unregisterTetheringEventCallback")
            .filter { m -> m.parameterTypes.any { p ->
                p == iface || (iface != null && p.isAssignableFrom(iface))
            } }
        val m = cands.firstOrNull()
        if (m == null) {
            errorText = "no unregisterTetheringEventCallback method accepting the callback"
        } else {
            try {
                m.isAccessible = true
                val a = m.parameterTypes.map { p ->
                    if (iface != null && p.isAssignableFrom(iface)) proxy else null
                }.toTypedArray()
                m.invoke(manager, *a)
                outcome = "unregistered via " + signatureOf(m)
            } catch (e: Exception) {
                errorText = exactError(e)
            }
        }
        tetheringCallbackProxy = null
        tetheringCallbackInterface = null
        tetheringManagerInstance = null
        tetheringExecutor = null
        executor?.shutdown()
        Log.i(TAG, "trialTetheringUnregister ($reason): $outcome error=$errorText")
        val out = JSObject().put("result", if (errorText == null) outcome else "refused")
            .put("detail", "reason=$reason")
        if (errorText != null) out.put("error", errorText)
        return out
    }

    @PluginMethod
    fun trialShizukuArp(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val result: JSObject = try {
                if (!Shizuku.pingBinder()) {
                    JSObject().put("result", "shizuku_not_running")
                } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(0)
                    JSObject().put("result", "permission_requested")
                } else {
                    // Shizuku 13.1.5 declares newProcess private; invoke it by reflection
                    // on our own classpath (no hidden-API surface involved).
                    val newProcess = Shizuku::class.java.getDeclaredMethod(
                        "newProcess",
                        Array<String>::class.java,
                        Array<String>::class.java,
                        String::class.java
                    )
                    newProcess.isAccessible = true
                    @Suppress("UNCHECKED_CAST")
                    val process = newProcess.invoke(
                        null, arrayOf("cat", "/proc/net/arp"), null, null
                    ) as Process
                    val output = withTimeoutOrNull(5000) {
                        process.inputStream.bufferedReader().readText()
                    }
                    if (output == null) {
                        runCatching { process.destroyForcibly() }
                        Log.w(TAG, "trialShizukuArp refused: timeout after 5000ms")
                        JSObject().put("result", "refused")
                            .put("error", "timeout after 5000ms reading cat /proc/net/arp stdout")
                    } else {
                        Log.i(TAG, "trialShizukuArp ok: ${output.lineSequence().count()} lines")
                        JSObject().put("result", "ok").put("output", output)
                    }
                }
            } catch (e: Exception) {
                val msg = exactError(e)
                Log.w(TAG, "trialShizukuArp refused: $msg")
                JSObject().put("result", "refused").put("error", msg)
            }
            call.resolve(result)
        }
    }

    // ---- M1e: Shizuku user-service bridge (lazy bind, cached proxy, never unbind) ----

    private fun awaitShizukuService(): Pair<String?, ISpikeUserService?> {
        try {
            if (!Shizuku.pingBinder()) return "shizuku_not_running" to null
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(0)
                return "permission_requested" to null
            }
            shizukuService?.let { if (it.asBinder().pingBinder()) return null to it }
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, SpikeUserService::class.java.name)
            ).daemon(false).processNameSuffix("service").debuggable(true).version(1)
            synchronized(this) {
                if (!shizukuBindRequested) {
                    shizukuBindRequested = true
                    Shizuku.bindUserService(args, shizukuConnection)
                }
            }
            val connected = shizukuBindLatch.await(10, TimeUnit.SECONDS)
            val svc = shizukuService
            if (connected && svc != null) return null to svc
            resetShizukuBindState()
            return "refused: Shizuku user service bind timed out after 10s" to null
        } catch (e: Exception) {
            resetShizukuBindState()
            return "refused: " + exactError(e) to null
        }
    }

    private fun shizukuOutcomeObject(outcome: String): JSObject =
        if (outcome == "shizuku_not_running" || outcome == "permission_requested") {
            JSObject().put("result", outcome)
        } else {
            JSObject().put("result", "refused").put("error", outcome)
        }

    private fun jsFromJson(json: String): JSObject {
        val parsed = JSONObject(json)
        val out = JSObject()
        for (key in parsed.keys()) {
            out.put(key, parsed.get(key))
        }
        return out
    }

    private fun callShizukuService(call: PluginCall, block: (ISpikeUserService) -> String) {
        CoroutineScope(Dispatchers.IO).launch {
            val (outcome, service) = awaitShizukuService()
            if (service == null) {
                call.resolve(shizukuOutcomeObject(outcome ?: "refused: unknown Shizuku state"))
                return@launch
            }
            val result = try {
                jsFromJson(block(service))
            } catch (e: Exception) {
                Log.w(TAG, "Shizuku service call refused: ${exactError(e)}")
                JSObject().put("result", "refused").put("error", exactError(e))
            }
            call.resolve(result)
        }
    }

    @PluginMethod
    fun trialShizukuServiceArp(call: PluginCall) {
        callShizukuService(call) { it.arpCat() }
    }

    @PluginMethod
    fun trialShizukuSoftAp(call: PluginCall) {
        callShizukuService(call) { it.softApCallbackTrial() }
    }

    @PluginMethod
    fun trialShizukuMethodList(call: PluginCall) {
        callShizukuService(call) { it.wifiMethodList() }
    }

    @PluginMethod
    fun trialShizukuDisconnect(call: PluginCall) {
        val mac = call.getString("mac") ?: ""
        callShizukuService(call) { it.forceDisconnectTrial(mac) }
    }

    @PluginMethod
    fun trialShizukuSoftApConfig(call: PluginCall) {
        callShizukuService(call) { it.softApConfigSummary() }
    }

    @PluginMethod
    fun trialShizukuBlockMac(call: PluginCall) {
        val mac = call.getString("mac") ?: ""
        callShizukuService(call) { it.blockMac(mac) }
    }

    @PluginMethod
    fun trialShizukuUnblockMac(call: PluginCall) {
        val mac = call.getString("mac") ?: ""
        callShizukuService(call) { it.unblockMac(mac) }
    }

    // ---- S5: disconnect reflection list + gated attempt ----

    private fun disconnectCandidates(): List<Method> {
        val wmClass = WifiManager::class.java
        return (wmClass.methods.asList() + wmClass.declaredMethods.asList())
            .distinctBy { it.toGenericString() }
            .filter { m ->
                val n = m.name.lowercase()
                n.contains("disconnect") || n.contains("force") || n.contains("removeclient")
            }
            .sortedBy { it.toGenericString() }
    }

    @PluginMethod
    fun trialDisconnectList(call: PluginCall) {
        try {
            val methods = disconnectCandidates()
            val arr = JSArray()
            for (m in methods) {
                arr.put(JSObject().put("name", m.name)
                    .put("parameters", JSArray(m.parameterTypes.map { it.name }))
                    .put("declaringClass", m.declaringClass.name)
                    .put("signature", signatureOf(m)))
            }
            Log.i(TAG, "trialDisconnectList: ${methods.size} methods (list only, nothing invoked)")
            call.resolve(JSObject().put("result", "ok").put("count", methods.size).put("methods", arr))
        } catch (e: Exception) {
            val msg = exactError(e)
            Log.w(TAG, "trialDisconnectList failed: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg)
                .put("count", 0).put("methods", JSArray()))
        }
    }

    private fun macBytes(mac: String): ByteArray =
        mac.split(":").map { it.toInt(16).toByte() }.toByteArray()

    private fun buildMacArg(param: Class<*>, mac: String): Any? {
        return when {
            param == String::class.java -> mac
            param == ByteArray::class.java -> macBytes(mac)
            param.name == "android.net.MacAddress" -> {
                val fromString = runCatching { param.getMethod("fromString", String::class.java) }.getOrNull()
                if (fromString != null) runCatching { fromString.invoke(null, mac) }.getOrNull()
                else runCatching {
                    param.getMethod("fromBytes", ByteArray::class.java).invoke(null, macBytes(mac))
                }.getOrNull()
            }
            else -> null // Only MAC-shaped params (String/MacAddress/byte[]) are buildable; all else skips.
        }
    }

    @PluginMethod
    fun trialDisconnect(call: PluginCall) {
        val mac = call.getString("mac")?.trim()?.lowercase()
        if (!DEBUG_TRIALS) {
            Log.i(TAG, "trialDisconnect blocked: debug_disabled (mac supplied: ${mac != null})")
            call.resolve(JSObject().put("result", "debug_disabled")
                .put("detail", "DEBUG_TRIALS is false in this build; controller flips it for S5.")
                .put("macProvided", !mac.isNullOrBlank()))
            return
        }
        if (mac.isNullOrBlank() || !MAC_REGEX.matches(mac)) {
            call.resolve(JSObject().put("result", "refused")
                .put("error", "mac_required_valid: pass an explicit colon MAC for this call, no default exists"))
            return
        }
        val wm = wifiManager()
        if (wm == null) {
            call.resolve(JSObject().put("result", "refused").put("error", "WifiManager service unavailable").put("mac", mac))
            return
        }
        val attempts = JSArray()
        var invokedMethod: String? = null
        var lastInvokedMethod: String? = null
        for (m in disconnectCandidates()) {
            if (m.parameterCount == 0) {
                attempts.put(JSObject().put("method", signatureOf(m)).put("outcome", "skipped_no_parameters"))
                continue
            }
            // Only invoke when every parameter is MAC-shaped (String, MacAddress, byte[]).
            val badParam = m.parameterTypes.firstOrNull { pt ->
                pt != String::class.java && pt != ByteArray::class.java && pt.name != "android.net.MacAddress"
            }
            if (badParam != null) {
                attempts.put(JSObject().put("method", signatureOf(m))
                    .put("outcome", "skipped_non_mac_parameter:" + badParam.name))
                continue
            }
            val args = arrayOfNulls<Any>(m.parameterCount)
            var buildFailed: String? = null
            for ((i, pt) in m.parameterTypes.withIndex()) {
                val built = buildMacArg(pt, mac)
                if (built == null) { buildFailed = pt.name; break }
                args[i] = built
            }
            if (buildFailed != null) {
                attempts.put(JSObject().put("method", signatureOf(m))
                    .put("outcome", "skipped_mac_arg_build_failed:" + buildFailed))
                continue
            }
            try {
                m.isAccessible = true
                val r = m.invoke(wm, *args)
                val outcome = "invoked_return=" + (r?.toString() ?: "void/null")
                attempts.put(JSObject().put("method", signatureOf(m)).put("outcome", outcome))
                Log.i(TAG, "trialDisconnect invoked ${signatureOf(m)} for $mac -> $outcome")
                lastInvokedMethod = signatureOf(m)
                if (r == true) {
                    // Stop early only on a true result; false/void attempts keep going.
                    invokedMethod = signatureOf(m)
                    break
                }
            } catch (e: Exception) {
                val outcome = "refused: " + exactError(e)
                attempts.put(JSObject().put("method", signatureOf(m)).put("outcome", outcome))
                Log.w(TAG, "trialDisconnect ${signatureOf(m)} refused: $outcome")
            }
        }
        call.resolve(JSObject()
            .put("result", if (invokedMethod != null) "invoked" else "refused")
            .put("mac", mac)
            .put("methodTried", invokedMethod ?: lastInvokedMethod ?: "none_invoked")
            .put("attempts", attempts))
    }

    // ---- S6: watch foreground service ----

    @PluginMethod
    fun trialWatchStart(call: PluginCall) {
        try {
            val intent = android.content.Intent(context, SpikeWatchService::class.java)
            context.startForegroundService(intent)
            Log.i(TAG, "trialWatchStart: service start requested")
            call.resolve(JSObject().put("result", "started"))
        } catch (e: Exception) {
            val msg = exactError(e)
            Log.w(TAG, "trialWatchStart refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg))
        }
    }

    @PluginMethod
    fun trialWatchStop(call: PluginCall) {
        try {
            val intent = android.content.Intent(context, SpikeWatchService::class.java)
            val delivered = context.stopService(intent)
            Log.i(TAG, "trialWatchStop: stopService delivered=$delivered")
            call.resolve(JSObject().put("result", "stopped").put("serviceIntentDelivered", delivered))
        } catch (e: Exception) {
            val msg = exactError(e)
            Log.w(TAG, "trialWatchStop refused: $msg")
            call.resolve(JSObject().put("result", "refused").put("error", msg))
        }
    }
}
