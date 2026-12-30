package com.michaelobele.phm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.net.Inet4Address
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Product bridge (M2a). All privileged work happens in the Shizuku
 * user service (shell uid); this plugin binds it lazily, merges its
 * SoftApCallback snapshot with service ARP reads, and degrades to
 * named-reason empty shapes when Shizuku is unavailable. Never throws
 * past the bridge except by resolving invalid_argument shapes.
 */
@CapacitorPlugin(name = "Phm")
class PhmPlugin : Plugin() {

    companion object {
        private const val TAG = "PhmPlugin"
        private const val ALERT_CHANNEL_ID = "phm-alerts"
        // Anchored: whole-input validation only (block/unblock argument checks).
        private val MAC_REGEX = Regex("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")

        // Unanchored: extraction via findAll inside bracketed list strings
        // such as "[aa:bb:cc:dd:ee:ff, 00:11:22:33:44:55]".
        private val MAC_FIND_REGEX = Regex("([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
    }

    private var phmService: IPhmUserService? = null
    private var phmBindRequested = false

    @Volatile
    private var phmBindLatch = CountDownLatch(1)

    private fun resetBindState() {
        synchronized(this) {
            phmService = null
            phmBindRequested = false
            phmBindLatch = CountDownLatch(1)
        }
    }

    private val phmConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            phmService = if (binder == null) null else IPhmUserService.Stub.asInterface(binder)
            Log.i(TAG, "Phm user service connected: $name binder=${binder != null}")
            phmBindLatch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Phm user service disconnected: $name")
            resetBindState()
        }
    }

    // ---- watch config pushed from TS (setWatchConfig) ----

    @Volatile
    private var watchEnabledCached = false

    @Volatile
    private var fgsRunning = false

    @Volatile
    private var watchIntervalSeconds = 5

    @Volatile
    private var alertOnJoin = true

    @Volatile
    private var alertOnUnknown = true

    @Volatile
    private var watchInBackground = false

    @Volatile
    private var showPersistentNotification = true

    @Volatile
    private var hotspotOnCached = false

    @Volatile
    private var knownMacs: Set<String> = emptySet()

    private var pollJob: Job? = null

    // Fingerprints present at the previous poll cycle (plugin-memory only).
    private val alertTracker = mutableSetOf<String>()

    // Presence set from the latest merge cycle (callback set when callbackLive,
    // otherwise the ARP-union touched set). Alert tracker pruning follows this.
    @Volatile
    private var lastCyclePresence: Set<String> = emptySet()

    private fun exactError(e: Throwable): String {
        val cause = if (e is java.lang.reflect.InvocationTargetException) e.targetException ?: e else e
        return cause.javaClass.name + ": " + (cause.message ?: "(no message)")
    }

    /**
     * Returns (outcome, service). Degraded-reason mapping (the ONE mapping for
     * every Phm return):
     *  - Shizuku binder absent        -> "shizuku_not_running"
     *  - grant missing (request sent) -> "permission_required"
     *  - bind/service failure         -> "refused: ..." at this layer, mapped by
     *    callers to "service_unavailable" where a reason enum is required.
     * "not_granted" is never emitted. Null outcome = bound.
     */
    private fun awaitService(timeoutMs: Long = 10_000): Pair<String?, IPhmUserService?> {
        try {
            if (!Shizuku.pingBinder()) return "shizuku_not_running" to null
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(0)
                return "permission_required" to null
            }
            phmService?.let { if (it.asBinder().pingBinder()) return null to it }
            val args = Shizuku.UserServiceArgs(
                ComponentName(context.packageName, PhmUserService::class.java.name)
            ).daemon(false).processNameSuffix("phm-service").debuggable(true).version(1)
            synchronized(this) {
                if (!phmBindRequested) {
                    phmBindRequested = true
                    Shizuku.bindUserService(args, phmConnection)
                }
            }
            val connected = phmBindLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            val svc = phmService
            if (connected && svc != null) return null to svc
            resetBindState()
            return "refused: Phm user service bind timed out after ${timeoutMs}ms" to null
        } catch (e: Exception) {
            resetBindState()
            return "refused: " + exactError(e) to null
        }
    }

    private fun shizukuRunningSafe(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun shizukuGrantedSafe(): Boolean =
        runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    private fun jsFromJson(json: String): JSObject {
        val parsed = JSONObject(json)
        val out = JSObject()
        for (key in parsed.keys()) out.put(key, parsed.get(key))
        return out
    }

    private fun degradedObject(outcome: String?): JSObject {
        val out = JSObject()
        putDegraded(out, outcome)
        return out
    }

    /**
     * The one degraded-reason mapping: only documented tokens reach
     * `degradedReason`; exact free-form text goes to a separate `error` field.
     */
    private fun degradedToken(outcome: String?): String? = when (outcome) {
        null, "shizuku_not_running", "permission_required", "service_unavailable" -> outcome
        else -> "service_unavailable"
    }

    private fun putDegraded(out: JSObject, outcome: String?) {
        val token = degradedToken(outcome)
        out.put("degradedReason", token ?: JSONObject.NULL)
        if (token == "service_unavailable" && outcome != null && outcome != token) {
            out.put("error", outcome)
        }
    }

    // ---- presence journal (app-private file, capped 500, seq-cursor drained by TS) ----

    private val journalLock = Object()
    private var journalLoaded = false
    private var journalNextSeq = 1L
    private val journalEntries = mutableListOf<JSONObject>()
    private var lastJournalLoadError: String? = null

    // Entries appended while no load has ever succeeded. They carry no seq yet:
    // seqs are assigned only after a successful load, merged ahead of newer
    // appends, so a failed load can never overwrite the unreadable real file.
    private val pendingJournalEntries = mutableListOf<JSONObject>()

    private fun journalFile() = java.io.File(context.filesDir, "phm-journal.json")

    /** Returns true when loaded (or already loaded). Failure stays retryable. */
    private fun loadJournalLocked(): Boolean {
        if (journalLoaded) return true
        val f = journalFile()
        try {
            if (!f.exists()) {
                // Explicitly absent file = empty journal: a successful load.
                journalLoaded = true
                lastJournalLoadError = null
                return true
            }
            val root = JSONObject(f.readText())
            val loaded = mutableListOf<JSONObject>()
            var maxSeq = 0L
            val arr = root.optJSONArray("entries")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let {
                        loaded.add(it)
                        maxSeq = maxOf(maxSeq, it.optLong("seq", 0L))
                    }
                }
            }
            journalEntries.clear()
            journalEntries.addAll(loaded)
            // Recover nextSeq from the data itself: a torn write must never
            // reissue a seq at or below a TS-advanced cursor.
            journalNextSeq = maxOf(root.optLong("nextSeq", 1L), maxSeq + 1)
            journalLoaded = true
            lastJournalLoadError = null
            return true
        } catch (e: java.io.FileNotFoundException) {
            journalEntries.clear()
            journalNextSeq = 1L
            journalLoaded = true
            lastJournalLoadError = null
            return true
        } catch (e: Exception) {
            // Corrupt/failed load: keep loaded=false so a later retry can
            // succeed. Pending entries are untouched (separate list).
            journalEntries.clear()
            journalNextSeq = 1L
            lastJournalLoadError = exactError(e)
            Log.w(TAG, "journal load failed (will retry next append): ${exactError(e)}")
            return false
        }
    }

    private fun persistJournalLocked() {
        val root = JSONObject().put("nextSeq", journalNextSeq)
            .put("entries", org.json.JSONArray(journalEntries))
        val tmp = java.io.File(context.filesDir, "phm-journal.json.tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(journalFile())) {
            // Keep entries in memory; the next append retries the persist with
            // the full state. Surface via the caller's catch-log pattern.
            throw java.io.IOException(
                "journal renameTo failed (entries=${journalEntries.size}, nextSeq=$journalNextSeq)"
            )
        }
    }

    /** Assign seqs to pending entries (oldest first) and fold them into the journal. */
    private fun mergePendingLocked() {
        if (pendingJournalEntries.isEmpty()) return
        for (pending in pendingJournalEntries) {
            pending.put("seq", journalNextSeq++)
            journalEntries.add(pending)
        }
        pendingJournalEntries.clear()
        while (journalEntries.size > 500) journalEntries.removeAt(0)
    }

    /** Append one presence transition. Never throws past the cycle. */
    private fun appendJournal(fp: String, kind: String, atMs: Long) {
        try {
            synchronized(journalLock) {
                val entry = JSONObject().put("fp", fp).put("kind", kind).put("at", atMs)
                if (!loadJournalLocked()) {
                    // No successful load yet: defer persist entirely. The entry
                    // waits pending (no seq consumed) until a load succeeds.
                    pendingJournalEntries.add(entry)
                    Log.w(TAG, "journal append deferred (load pending): $fp $kind")
                    return
                }
                mergePendingLocked()
                entry.put("seq", journalNextSeq++)
                journalEntries.add(entry)
                while (journalEntries.size > 500) journalEntries.removeAt(0)
                persistJournalLocked()
            }
        } catch (e: Exception) {
            Log.w(TAG, "journal append failed: ${exactError(e)}")
        }
    }

    @PluginMethod
    fun drainJournal(call: PluginCall) {
        val since = call.getInt("since")?.toLong() ?: 0L
        try {
            synchronized(journalLock) {
                if (!loadJournalLocked()) {
                    call.resolve(
                        JSObject().put("entries", JSArray()).put("cursor", since)
                            .put("degradedReason", "service_unavailable")
                            .put("error", lastJournalLoadError ?: "journal load failed")
                    )
                    return
                }
                mergePendingLocked()
                try {
                    persistJournalLocked()
                } catch (e: Exception) {
                    // Hold the cursor: returning these entries now would let TS
                    // advance past seqs that a process death before the next
                    // successful persist could reissue on reload. Entries stay
                    // in memory and drain retries while persist keeps failing.
                    Log.w(TAG, "journal persist after merge failed: ${exactError(e)}")
                    call.resolve(
                        JSObject().put("entries", JSArray()).put("cursor", since)
                            .put("degradedReason", "service_unavailable")
                            .put("error", exactError(e))
                    )
                    return
                }
                val out = JSObject()
                val arr = JSArray()
                var cursor = since
                for (entry in journalEntries) {
                    val seq = entry.optLong("seq", 0L)
                    if (seq > since) {
                        arr.put(jsFromJson(entry.toString()))
                        if (seq > cursor) cursor = seq
                    }
                }
                out.put("entries", arr).put("cursor", cursor)
                    .put("degradedReason", JSONObject.NULL)
                call.resolve(out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "drainJournal failed: ${exactError(e)}")
            call.resolve(
                JSObject().put("entries", JSArray()).put("cursor", since)
                    .put("degradedReason", "service_unavailable")
                    .put("error", exactError(e))
            )
        }
    }

    private fun fingerprintFor(mac: String): String = mac.lowercase()

    private fun iso(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    // ---- own SoftAP address derivation (app-uid LinkProperties) ----

    private fun deriveOwnApAddress(): Pair<String?, String> {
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
                    if (score <= 0) continue
                    if (best == null || score > best!!.second) {
                        best = ip to score
                        bestSource = "linkProperties:$iface"
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "LinkProperties derivation failed: ${exactError(e)}")
        }
        if (best != null) return best!!.first to (bestSource ?: "linkProperties")
        try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val dhcpGetter = wm?.javaClass?.methods?.firstOrNull { it.name == "getDhcpInfo" }
            val dhcp = dhcpGetter?.invoke(wm)
            val gatewayField = dhcp?.javaClass?.getDeclaredField("gateway")
            if (gatewayField != null) {
                gatewayField.isAccessible = true
                val v = gatewayField.getInt(dhcp)
                val ip = "${v and 0xff}.${(v shr 8) and 0xff}.${(v shr 16) and 0xff}.${(v shr 24) and 0xff}"
                if (!ip.startsWith("0.")) return ip to "dhcpGateway"
            }
        } catch (e: Exception) {
            Log.w(TAG, "DHCP gateway derivation failed: ${exactError(e)}")
        }
        return null to "subnet_unknown"
    }

    // ---- discovery merge state ----

    private class ClientState(
        val mac: String,
        var ip: String?,
        var hostname: String,
        var hostnameSource: String = "",
        val firstSeenMs: Long,
        var lastSeenMs: Long,
        var confirmed: Boolean,
        var misses: Int = 0
    )

    private val cycleLock = Object()
    private val clientStates = linkedMapOf<String, ClientState>()
    private val blockedMacs = mutableSetOf<String>()

    @Volatile
    private var blockedSeeded = false

    // Incremented on every block/unblock mutation; seeding compares its value
    // across the summary read so a racing unblock cannot be resurrected.
    @Volatile
    private var blockedGeneration = 0L

    // Keyed by "mac|ip" -> (hostname, source); only non-empty hostnames are
    // stored, and a hit is usable only when the current ARP snapshot still
    // maps that IP to that MAC.
    private val hostnameCache = mutableMapOf<String, Pair<String, String>>()

    /**
     * Seed [blockedMacs] from the live config blocked list (service summary),
     * so a plugin restart cannot re-emit a blocked MAC from a stale ARP row.
     * Runs once on the first successful merge cycle / bind; retries on failure.
     */
    private fun seedBlockedMacs(service: IPhmUserService) {
        if (blockedSeeded) return
        val generationBefore = blockedGeneration
        try {
            val parsed = JSONObject(service.softApConfigSummary())
            if (parsed.optString("result") != "ok") return
            val fields = parsed.optJSONArray("fields") ?: return
            val found = mutableSetOf<String>()
            for (i in 0 until fields.length()) {
                val field = fields.optJSONObject(i) ?: continue
                if (!field.optString("name").lowercase().contains("block")) continue
                for (match in MAC_FIND_REGEX.findAll(field.optString("value", ""))) {
                    found.add(match.value.lowercase())
                }
            }
            synchronized(cycleLock) {
                if (blockedGeneration != generationBefore) {
                    // A block/unblock landed during the read: discard this stale
                    // snapshot and retry seeding on the next cycle.
                    Log.i(TAG, "blockedMacs seed discarded (generation changed during read)")
                    return
                }
                blockedMacs.addAll(found)
            }
            blockedSeeded = true
            Log.i(TAG, "blockedMacs seeded from live config: $found")
        } catch (e: Exception) {
            Log.w(TAG, "blockedMacs seed failed (will retry next cycle): ${exactError(e)}")
        }
    }

    private fun clientToJS(st: ClientState): JSObject =
        JSObject()
            .put("fingerprint", fingerprintFor(st.mac))
            .put("mac", st.mac)
            .put("ip", st.ip ?: JSONObject.NULL)
            .put("hostname", st.hostname)
            .put("hostnameSource", st.hostnameSource)
            .put("firstSeenAt", iso(st.firstSeenMs))
            .put("lastSeenAt", iso(st.lastSeenMs))
            .put("confirmed", st.confirmed)

    private data class ArpRow(val ip: String, val mac: String, val iface: String)

    private fun parseArpOutput(output: String): List<ArpRow> {
        val rows = mutableListOf<ArpRow>()
        for (line in output.lineSequence().drop(1)) {
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 6) continue
            val mac = t[3].lowercase()
            if (mac == "00:00:00:00:00:00" || t[2] == "0x0") continue
            rows.add(ArpRow(ip = t[0], mac = mac, iface = t[5]))
        }
        return rows
    }

    /**
     * ARP rows may contribute a client only inside the derived own SoftAP /24
     * and, when a SoftAP interface name is known from derivation, on that
     * interface. This keeps the upstream wlan0 gateway (different subnet and
     * interface) out of the client list. Callback clients are unaffected.
     */
    private fun filterArpRows(rows: List<ArpRow>): Map<String, String> {
        val (ownIp, ownSource) = deriveOwnApAddress()
        if (ownIp == null) return emptyMap()
        val prefix = ownIp.substringBeforeLast(".") + "."
        val softApIface = ownSource.removePrefix("linkProperties:")
            .takeIf { ownSource.startsWith("linkProperties:") }
        val byMac = linkedMapOf<String, String>()
        for (row in rows) {
            if (!row.ip.startsWith(prefix)) continue
            if (softApIface != null && row.iface != softApIface) continue
            byMac[row.mac] = row.ip
        }
        return byMac
    }

    private fun resolveHostname(
        service: IPhmUserService,
        mac: String,
        ip: String?,
        current: String,
        currentSource: String,
        arpByMac: Map<String, String>
    ): Pair<String, String> {
        if (ip == null) return current to currentSource
        val key = "$mac|$ip"
        val cached = hostnameCache[key]
        // A cached entry is usable only while this cycle's ARP snapshot still
        // maps the IP to this MAC (guards against address reuse by another device).
        if (cached != null && arpByMac[mac] == ip) return cached
        val parsed = try {
            JSONObject(service.enrich(ip))
        } catch (e: Exception) {
            Log.w(TAG, "enrich failed for $ip: ${exactError(e)}")
            return current to currentSource
        }
        val hostname = parsed.optString("hostname", "")
        val source = parsed.optString("source", "")
        // Cache only non-empty results (keyed MAC+IP); empties retry next cycle.
        if (hostname.isNotEmpty()) {
            hostnameCache[key] = hostname to source
            return hostname to source
        }
        return current to currentSource
    }

    /** One merge cycle. Caller must hold no locks. Returns clients JSON array. */
    private fun runCycle(service: IPhmUserService): JSArray {
        seedBlockedMacs(service)
        synchronized(cycleLock) {
            val now = System.currentTimeMillis()
            val snapshot = JSONObject(service.snapshot())
            val callbackLive = snapshot.optBoolean("callbackLive", false)
            val snapClients = snapshot.optJSONArray("clients") ?: JSArrayRawEmpty
            val arpByMac: Map<String, String> = try {
                val arpJson = JSONObject(service.arpCat())
                if (arpJson.optString("result") == "ok") {
                    filterArpRows(parseArpOutput(arpJson.optString("output", "")))
                } else emptyMap()
            } catch (e: Exception) {
                Log.w(TAG, "arpCat in cycle failed: ${exactError(e)}")
                emptyMap()
            }
            val seen = mutableSetOf<String>()
            val joined = mutableListOf<ClientState>()
            fun touch(mac: String, ip: String?, confirmed: Boolean) {
                val st = clientStates[mac] ?: ClientState(
                    mac = mac, ip = ip, hostname = "", firstSeenMs = now, lastSeenMs = now,
                    confirmed = confirmed
                ).also { clientStates[mac] = it; joined.add(it) }
                if (ip != null) st.ip = ip
                val (resolvedHost, resolvedSource) =
                    resolveHostname(service, mac, st.ip, st.hostname, st.hostnameSource, arpByMac)
                st.hostname = resolvedHost
                st.hostnameSource = resolvedSource
                st.lastSeenMs = now
                st.confirmed = confirmed
                st.misses = 0
                seen.add(mac)
            }
            for (i in 0 until snapClients.length()) {
                val entry = snapClients.optJSONObject(i) ?: continue
                val mac = entry.optString("mac", "").lowercase()
                if (!MAC_REGEX.matches(mac)) continue
                if (blockedMacs.contains(mac)) continue
                touch(mac, arpByMac[mac], true)
            }
            // Presence source: when the callback is live, the callback MAC set
            // is association truth — ARP-only entries never create presence
            // (stale complete ARP rows otherwise mask leaves for minutes).
            // ARP still enriches IPs for callback MACs above. When the callback
            // is not live, the ARP-union fallback applies unchanged.
            if (!callbackLive) {
                for ((mac, ip) in arpByMac) {
                    if (seen.contains(mac) || blockedMacs.contains(mac)) continue
                    touch(mac, ip, true)
                }
            }
            val left = mutableListOf<ClientState>()
            val it = clientStates.entries.iterator()
            while (it.hasNext()) {
                val (mac, st) = it.next()
                if (seen.contains(mac)) continue
                st.misses++
                if (st.misses >= 2) {
                    it.remove()
                    left.add(st)
                }
            }
            val out = JSArray()
            for (st in clientStates.values) {
                if (blockedMacs.contains(st.mac)) continue
                out.put(clientToJS(st))
            }
            for (st in joined) {
                if (!blockedMacs.contains(st.mac)) notifyListeners("clientJoined", clientToJS(st))
            }
            for (st in left) {
                appendJournal(st.mac, "left", st.lastSeenMs)
                notifyListeners("clientLeft", clientToJS(st))
            }
            // Presence for alert evaluation: exactly this cycle's touched set.
            lastCyclePresence = seen.toSet()
            return out
        }
    }

    private val JSArrayRawEmpty = org.json.JSONArray()

    private fun snapshotHotspotFields(service: IPhmUserService): Triple<String, JSONObject?, Int> {
        // Returns (state, softApInfo|null, clientCount)
        return try {
            val snapshot = JSONObject(service.snapshot())
            val callbackLive = snapshot.optBoolean("callbackLive", false)
            val infoRaw = snapshot.opt("softApInfo")
            val info = infoRaw as? JSONObject
            val clientsRaw = snapshot.optJSONArray("clients")
            val count = clientsRaw?.length() ?: 0
            val ssid = info?.optString("ssid", "") ?: ""
            // WifiManager AP state values: DISABLED=10, ENABLED=12 (framework-stable).
            val apState = (snapshot.opt("stateChanged") as? JSONObject)?.optInt("state", -1) ?: -1
            // Precedence: numeric callback state, else service apEnabled
            // (reflective isWifiApEnabled — callbacks may cease when AP stops),
            // else SSID/callbackLive heuristics.
            val apEnabledState: String? = when {
                snapshot.has("apEnabled") && !snapshot.isNull("apEnabled") ->
                    if (snapshot.optBoolean("apEnabled")) "on" else "off"
                else -> null
            }
            val state = when {
                apState == 10 -> "off"
                apState == 12 -> "on"
                apEnabledState != null -> apEnabledState
                info != null && ssid.isNotEmpty() -> "on"
                callbackLive -> "on"
                else -> "unknown"
            }
            // Off: no stale config display values, count forced to 0.
            Triple(state, if (state == "off") null else info, if (state == "off") 0 else count)
        } catch (e: Exception) {
            Log.w(TAG, "snapshotHotspotFields failed: ${exactError(e)}")
            Triple("unknown", null, 0)
        }
    }

    @PluginMethod
    fun getCapabilities(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val started = System.currentTimeMillis()
            val running = shizukuRunningSafe()
            var granted = false
            var degradedReason: String? = null
            var degradedError: String? = null
            if (!running) {
                degradedReason = "shizuku_not_running"
            } else {
                granted = runCatching {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }.getOrDefault(false)
                if (!granted) {
                    runCatching { Shizuku.requestPermission(0) }
                    degradedReason = "permission_required"
                }
            }
            var serviceBound = false
            var callbackLive = false
            var arpReadable = false
            var blockWritable = false
            var maxClients: Int? = null
            var hotspotState = "unknown"
            var ssid: String? = null
            var band: String? = null
            var frequencyMhz: Int? = null
            var frequencySource = "none"
            if (granted) {
                val (outcome, service) = awaitService(3000)
                if (service != null) {
                    serviceBound = true
                    try {
                        val snapshot = JSONObject(service.snapshot())
                        callbackLive = snapshot.optBoolean("callbackLive", false)
                        val capRaw = snapshot.opt("capability")
                        val cap = capRaw as? JSONObject
                        val maxStr = cap?.optString("getMaxSupportedClients", "") ?: ""
                        maxClients = maxStr.toIntOrNull()
                        val infoRaw = snapshot.opt("softApInfo")
                        val info = infoRaw as? JSONObject
                        if (info != null) {
                            val s = info.optString("ssid", "")
                            if (s.isNotEmpty()) ssid = s
                            band = info.optString("band", "").ifEmpty { null }
                            frequencyMhz = info.opt("frequencyMhz") as? Int
                            frequencySource = info.optString("frequencySource", "none").ifEmpty { "none" }
                            hotspotState = if (ssid != null || callbackLive) "on" else "unknown"
                            blockWritable = true
                        } else if (callbackLive) {
                            hotspotState = "on"
                        }
                        // Same precedence as getHotspotState: numeric AP state,
                        // else service apEnabled, else SSID/callbackLive. A
                        // persisted SSID must not read "on" while the AP is off.
                        val apState = (snapshot.opt("stateChanged") as? JSONObject)?.optInt("state", -1) ?: -1
                        if (apState == 10) hotspotState = "off"
                        else if (apState == 12) hotspotState = "on"
                        else if (snapshot.has("apEnabled") && !snapshot.isNull("apEnabled")) {
                            hotspotState = if (snapshot.optBoolean("apEnabled")) "on" else "off"
                        }
                        if (hotspotState == "off") {
                            ssid = null
                            band = null
                            frequencyMhz = null
                            frequencySource = "none"
                        }
                        val arpJson = JSONObject(service.arpCat())
                        arpReadable = arpJson.optString("result") == "ok"
                    } catch (e: Exception) {
                        degradedReason = "service_unavailable"
                        degradedError = exactError(e)
                        Log.w(TAG, "getCapabilities service probe failed: ${exactError(e)}")
                    }
                } else {
                    degradedReason = degradedToken(outcome)
                    if (degradedReason == "service_unavailable" && outcome != null && outcome != degradedReason) {
                        degradedError = outcome
                    }
                }
            }
            val (ownIp, _) = deriveOwnApAddress()
            val subnet = ownIp?.let { it.substringBeforeLast(".") + ".0/24" }
            val out = JSObject()
                .put("androidVersion", Build.VERSION.RELEASE ?: "unknown")
                .put("sdkInt", Build.VERSION.SDK_INT)
                .put("model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                .put("hotspotState", hotspotState)
                .put("shizukuRunning", running)
                .put("shizukuGranted", granted)
                .put("serviceBound", serviceBound)
                .put("callbackLive", callbackLive)
                .put("arpReadableViaService", arpReadable)
                .put("blockWritable", blockWritable)
                .put("hotspotSsid", ssid ?: JSONObject.NULL)
                .put("hotspotBand", band ?: JSONObject.NULL)
                .put("hotspotFrequencyMhz", frequencyMhz ?: JSONObject.NULL)
                .put("frequencySource", frequencySource)
                .put("maxClients", maxClients ?: JSONObject.NULL)
                .put("subnet", subnet ?: JSONObject.NULL)
                .put("ownApAddress", ownIp ?: JSONObject.NULL)
                .put("degradedReason", degradedReason ?: JSONObject.NULL)
            if (degradedError != null) out.put("error", degradedError)
            Log.i(TAG, "getCapabilities bound=$serviceBound degraded=$degradedReason in ${System.currentTimeMillis() - started}ms")
            call.resolve(out)
        }
    }

    @PluginMethod
    fun getHotspotState(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            var degradedReason: String? = null
            var degradedError: String? = null
            var state = "unknown"
            var ssid: String? = null
            var band: String? = null
            var frequencyMhz: Int? = null
            var frequencySource = "none"
            var clientCount = 0
            val (outcome, service) = awaitService(3000)
            if (service != null) {
                val (snapState, info, count) = snapshotHotspotFields(service)
                state = snapState
                ssid = info?.optString("ssid", "")?.ifEmpty { null }
                band = info?.optString("band", "")?.ifEmpty { null }
                frequencyMhz = info?.opt("frequencyMhz") as? Int
                frequencySource = info?.optString("frequencySource", "none")?.ifEmpty { "none" } ?: "none"
                clientCount = count
            } else {
                degradedReason = degradedToken(outcome)
                if (degradedReason == "service_unavailable" && outcome != null && outcome != degradedReason) {
                    degradedError = outcome
                }
                // Public-state fallback: reflective isWifiApEnabled on WifiManager.
                try {
                    val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    val m = wm?.javaClass?.methods?.firstOrNull { it.name == "isWifiApEnabled" && it.parameterCount == 0 }
                    val enabled = m?.invoke(wm) as? Boolean
                    if (enabled != null) state = if (enabled) "on" else "off"
                } catch (e: Exception) {
                    Log.w(TAG, "isWifiApEnabled fallback failed: ${exactError(e)}")
                }
            }
            val out = JSObject()
                .put("state", state)
                .put("ssid", ssid ?: JSONObject.NULL)
                .put("band", band ?: JSONObject.NULL)
                .put("frequencyMhz", frequencyMhz ?: JSONObject.NULL)
                .put("frequencySource", frequencySource)
                .put("clientCount", clientCount)
                .put("degradedReason", degradedReason ?: JSONObject.NULL)
            if (degradedError != null) out.put("error", degradedError)
            call.resolve(out)
        }
    }

    /**
     * Blocked MACs from the live SoftApConfiguration (via the service summary's
     * blocked-list field). Degraded shapes mirror the other data methods.
     */
    @PluginMethod
    fun getBlockedMacs(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val (outcome, service) = awaitService()
            if (service == null) {
                call.resolve(degradedObject(outcome).put("macs", JSArray()))
                return@launch
            }
            try {
                val parsed = JSONObject(service.softApConfigSummary())
                if (parsed.optString("result") != "ok") {
                    call.resolve(
                        JSObject().put("macs", JSArray())
                            .put("degradedReason", "service_unavailable")
                            .put("error", parsed.optString("error", "softApConfigSummary failed"))
                    )
                    return@launch
                }
                val macs = JSArray()
                val found = linkedSetOf<String>()
                val fields = parsed.optJSONArray("fields")
                if (fields != null) {
                    for (i in 0 until fields.length()) {
                        val field = fields.optJSONObject(i) ?: continue
                        if (!field.optString("name").lowercase().contains("block")) continue
                        for (match in MAC_FIND_REGEX.findAll(field.optString("value", ""))) {
                            found.add(match.value.lowercase())
                        }
                    }
                }
                for (mac in found) macs.put(mac)
                call.resolve(JSObject().put("macs", macs).put("degradedReason", JSONObject.NULL))
            } catch (e: Exception) {
                Log.w(TAG, "getBlockedMacs failed: ${exactError(e)}")
                call.resolve(
                    JSObject().put("macs", JSArray())
                        .put("degradedReason", "service_unavailable")
                        .put("error", exactError(e))
                )
            }
        }
    }

    @PluginMethod
    fun getClients(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val (outcome, service) = awaitService()
            if (service == null) {
                call.resolve(degradedObject(outcome).put("clients", JSArray()))
                return@launch
            }
            try {
                val clients = runCycle(service)
                call.resolve(JSObject().put("clients", clients).put("degradedReason", JSONObject.NULL))
            } catch (e: Exception) {
                Log.w(TAG, "getClients failed: ${exactError(e)}")
                call.resolve(
                    JSObject().put("clients", JSArray())
                        .put("degradedReason", "service_unavailable")
                        .put("error", exactError(e))
                )
            }
        }
    }

    @PluginMethod
    fun probeNow(call: PluginCall) {
        CoroutineScope(Dispatchers.IO).launch {
            val started = System.currentTimeMillis()
            val (outcome, service) = awaitService()
            if (service == null) {
                val degraded = degradedObject(outcome)
                call.resolve(
                    degraded.put("clients", JSArray())
                        .put("probedAt", iso(started))
                        .put("durationMs", System.currentTimeMillis() - started)
                        .put("method", "none")
                )
                return@launch
            }
            try {
                val clients = runCycle(service)
                val duration = System.currentTimeMillis() - started
                val out = JSObject()
                    .put("clients", clients)
                    .put("probedAt", iso(started))
                    .put("durationMs", duration)
                    .put("method", "shizuku-service-snapshot+arp")
                    .put("degradedReason", JSONObject.NULL)
                notifyListeners(
                    "probeCompleted",
                    JSObject().put("clients", clients).put("probedAt", iso(started)).put("durationMs", duration)
                        .put("method", "shizuku-service-snapshot+arp")
                        .put("degradedReason", JSONObject.NULL)
                )
                call.resolve(out)
            } catch (e: Exception) {
                Log.w(TAG, "probeNow failed: ${exactError(e)}")
                call.resolve(
                    JSObject().put("clients", JSArray())
                        .put("probedAt", iso(started))
                        .put("durationMs", System.currentTimeMillis() - started)
                        .put("method", "none")
                        .put("degradedReason", "service_unavailable")
                        .put("error", exactError(e))
                )
            }
        }
    }

    private fun blockUnblock(call: PluginCall, add: Boolean) {
        val macRaw = call.getString("mac")?.trim()
        if (macRaw.isNullOrEmpty() || !MAC_REGEX.matches(macRaw)) {
            call.resolve(
                JSObject().put("ok", false).put("appliedVia", JSONObject.NULL)
                    .put("reason", "invalid_argument")
                    .put("error", "mac must be an explicit colon-form MAC argument, no default exists")
                    .put("mac", macRaw ?: JSONObject.NULL)
            )
            return
        }
        val mac = macRaw.lowercase()
        CoroutineScope(Dispatchers.IO).launch {
            val (outcome, service) = awaitService()
            if (service == null) {
                val reason = when (outcome) {
                    "shizuku_not_running" -> "shizuku_not_running"
                    "permission_required" -> "permission_required"
                    else -> "service_unavailable"
                }
                call.resolve(
                    JSObject().put("ok", false).put("appliedVia", JSONObject.NULL)
                        .put("reason", reason).put("mac", mac)
                        .put("error", outcome ?: JSONObject.NULL)
                )
                return@launch
            }
            try {
                val parsed = JSONObject(if (add) service.blockMac(mac) else service.unblockMac(mac))
                val svcResult = parsed.optString("result", "")
                val appliedRaw = parsed.opt("applied")
                val appliedBool = when (appliedRaw) {
                    is Boolean -> appliedRaw
                    is String -> appliedRaw.equals("true", ignoreCase = true)
                    else -> false
                }
                val setSource = parsed.optString("setSource", "")
                val appliedVia = when {
                    svcResult == "already_blocked" -> "already_blocked"
                    svcResult == "not_blocked" -> "not_blocked"
                    setSource.contains("IWifiManager") -> "binder_shell"
                    setSource.contains("WifiManager") -> "wifi_manager"
                    else -> null
                }
                val ok = svcResult == "ok" && appliedBool || svcResult == "already_blocked" || svcResult == "not_blocked"
                if (ok) {
                    synchronized(cycleLock) {
                        if (add) blockedMacs.add(mac) else blockedMacs.remove(mac)
                        blockedGeneration++
                    }
                }
                val out = JSObject()
                    .put("ok", ok)
                    .put("appliedVia", appliedVia ?: JSONObject.NULL)
                    .put("mac", mac)
                    .put("blockedCount", parsed.opt("blockedCount") ?: JSONObject.NULL)
                    .put("packageArg", parsed.optString("packageArg", "").ifEmpty { null } ?: JSONObject.NULL)
                    .put("appliedRaw", appliedRaw ?: JSONObject.NULL)
                when {
                    ok && svcResult == "ok" -> out.put("reason", JSONObject.NULL)
                    ok -> out.put("reason", svcResult)
                    svcResult == "invalid_argument" -> out.put("reason", "invalid_argument").put("error", parsed.optString("error", ""))
                    else -> {
                        out.put("reason", parsed.optString("error", svcResult).ifEmpty { svcResult })
                        val errs = JSArray()
                        val errText = parsed.optString("error", "")
                        if (errText.isNotEmpty()) errs.put(errText)
                        out.put("errors", errs)
                    }
                }
                call.resolve(out)
            } catch (e: Exception) {
                Log.w(TAG, "block/unblock service call failed: ${exactError(e)}")
                call.resolve(
                    JSObject().put("ok", false).put("appliedVia", JSONObject.NULL)
                        .put("reason", exactError(e)).put("mac", mac)
                )
            }
        }
    }

    @PluginMethod
    fun blockClient(call: PluginCall) = blockUnblock(call, true)

    @PluginMethod
    fun unblockClient(call: PluginCall) = blockUnblock(call, false)

    /**
     * Wake-relevant watch settings pushed from TS (called after every settings
     * write and at watch start). Absent fields keep their cached values.
     */
    @PluginMethod
    fun setWatchConfig(call: PluginCall) {
        call.getInt("intervalSeconds")?.let { watchIntervalSeconds = it.coerceIn(3, 30) }
        call.getBoolean("alertOnJoin")?.let { alertOnJoin = it }
        call.getBoolean("alertOnUnknown")?.let { alertOnUnknown = it }
        call.getBoolean("watchInBackground")?.let { watchInBackground = it }
        call.getBoolean("showPersistentNotification")?.let { showPersistentNotification = it }
        call.getArray("knownMacs")?.let { arr ->
            val set = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "")
                if (v.isNotEmpty()) set.add(v.lowercase())
            }
            knownMacs = set
        }
        if (watchEnabledCached) {
            // Apply the (possibly new) interval promptly.
            startPollLoop()
        }
        syncFgs()
        call.resolve(
            JSObject().put("ok", true)
                .put("intervalSeconds", watchIntervalSeconds)
                .put("alertOnJoin", alertOnJoin)
                .put("alertOnUnknown", alertOnUnknown)
                .put("watchInBackground", watchInBackground)
                .put("showPersistentNotification", showPersistentNotification)
                .put("knownCount", knownMacs.size)
        )
    }

    private val fgsLock = Any()

    // FGS gate: background watch + hotspot on + showPersistentNotification.
    private fun syncFgs() {
        synchronized(fgsLock) {
            val desired = watchEnabledCached && watchInBackground && showPersistentNotification && hotspotOnCached
            if (desired && !fgsRunning) startFgs() else if (!desired && fgsRunning) stopFgs()
        }
    }

    private fun startFgs() {
        try {
            val intent = Intent(context, PhmWatchService::class.java)
            context.startForegroundService(intent)
            fgsRunning = true
            Log.i(TAG, "PhmWatchService start requested")
        } catch (e: Exception) {
            Log.w(TAG, "startFgs refused: ${exactError(e)}")
        }
    }

    private fun stopFgs() {
        try {
            context.stopService(Intent(context, PhmWatchService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "stopFgs failed: ${exactError(e)}")
        }
        fgsRunning = false
        PhmWatchService.liveClientCount = -1
    }

    private fun startPollLoop() {
        pollJob?.cancel()
        pollJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                var hotspotRefreshed = false
                try {
                    val (_, service) = awaitService(3000)
                    hotspotOnCached = if (service != null) {
                        val on = snapshotHotspotFields(service).first == "on"
                        hotspotRefreshed = true
                        on
                    } else {
                        false
                    }
                    syncFgs()
                    var clientCount = -1
                    if (service != null) {
                        val clients = runCycle(service)
                        evaluateAlerts(clients)
                        clientCount = clients.length()
                    }
                    PhmWatchService.liveClientCount = if (fgsRunning) clientCount else -1
                    if (fgsRunning) {
                        runCatching {
                            context.startService(Intent(context, PhmWatchService::class.java))
                        }
                    }
                } catch (e: Exception) {
                    if (!hotspotRefreshed) {
                        hotspotOnCached = false
                        syncFgs()
                    }
                    Log.w(TAG, "watch poll cycle failed: ${exactError(e)}")
                }
                delay(watchIntervalSeconds * 1000L)
            }
        }
    }

    private fun stopPollLoop() {
        pollJob?.cancel()
        pollJob = null
    }

    /**
     * Alert rules live in the plugin so background cycles notify without the
     * WebView. Dedupe rule: TS never posts join notifications itself; the
     * plugin posts exactly one per newly-seen fingerprint per tracker cycle.
     * Unknown (not in pushed knownMacs) uses the unknown rule when enabled,
     * otherwise falls back to the join rule.
     */
    private fun evaluateAlerts(clients: JSArray) {
        // Presence = this cycle's callback (or fallback union) set, not the
        // two-miss output list: tracker pruning follows presence, so a client
        // absent one cycle and back the next is newly-seen again.
        val presence = lastCyclePresence
        val byFingerprint = mutableMapOf<String, Triple<String, String, String?>>()
        for (i in 0 until clients.length()) {
            val o = clients.optJSONObject(i) ?: continue
            val fp = o.optString("fingerprint", "")
            if (fp.isEmpty()) continue
            val mac = o.optString("mac", fp)
            val ip = if (o.isNull("ip")) null else o.optString("ip", "").ifEmpty { null }
            byFingerprint[fp] = Triple(fp, mac, ip)
        }
        val fresh = mutableListOf<String>()
        synchronized(alertTracker) {
            for (fp in presence) {
                if (!alertTracker.contains(fp)) fresh.add(fp)
            }
            alertTracker.clear()
            alertTracker.addAll(presence)
        }
        val hasNotifPermission =
            context.checkPermission(
                android.Manifest.permission.POST_NOTIFICATIONS,
                android.os.Process.myPid(),
                android.os.Process.myUid()
            ) == PackageManager.PERMISSION_GRANTED
        for (fp in fresh) {
            appendJournal(fp, "joined", System.currentTimeMillis())
            val entry = byFingerprint[fp]
            val mac = entry?.second ?: fp
            val ip = entry?.third
            val unknown = !knownMacs.contains(fp.lowercase())
            val kind = if (unknown && alertOnUnknown) "unknown" else "join"
            val enabledForKind = if (kind == "unknown") alertOnUnknown else alertOnJoin
            if (!enabledForKind) {
                Log.i(TAG, "alertDecision fp=$fp kind=$kind outcome=skipped:alerts_disabled")
                continue
            }
            if (!hasNotifPermission) {
                Log.i(TAG, "alertDecision fp=$fp kind=$kind outcome=skipped:permission_missing")
                continue
            }
            val shortMac = mac.lowercase()
            val body = if (ip != null) "$shortMac · $ip" else shortMac
            val postError = if (kind == "unknown") {
                postAlert(fp, "Unknown device joined", body)
            } else {
                postAlert(fp, "Device joined hotspot", body)
            }
            if (postError == null) {
                Log.i(TAG, "alertDecision fp=$fp kind=$kind outcome=posted")
            } else {
                Log.i(TAG, "alertDecision fp=$fp kind=$kind outcome=skipped:post_failed:$postError")
            }
        }
    }

    /** Returns null on actual enqueue, else the failure exception's simple name. */
    private fun postAlert(fingerprint: String, title: String, body: String): String? {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL_ID, "Hotspot alerts", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification: Notification = Notification.Builder(context, ALERT_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .build()
            nm.notify(fingerprint.hashCode(), notification)
            Log.i(TAG, "alert posted ($title): $body")
            return null
        } catch (e: Exception) {
            Log.w(TAG, "postAlert failed: ${exactError(e)}")
            return e.javaClass.simpleName
        }
    }

    @PluginMethod
    fun setWatchEnabled(call: PluginCall) {
        val enabled = call.getBoolean("enabled")
        if (enabled == null) {
            call.resolve(
                JSObject().put("enabled", false).put("result", "invalid_argument")
                    .put("error", "enabled must be an explicit boolean argument")
            )
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            // Idempotent enable: already enabled -> no-op returning current
            // state. Never clears the alert tracker or restarts the poll loop
            // without a real stopped->watching transition.
            if (enabled && watchEnabledCached) {
                var liveNow = false
                try {
                    val svc = phmService
                    if (svc != null && svc.asBinder().pingBinder()) {
                        liveNow = JSONObject(svc.snapshot()).optBoolean("callbackLive", false)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "getWatchState snapshot failed: ${exactError(e)}")
                }
                call.resolve(
                    JSObject().put("enabled", true).put("callbackLive", liveNow)
                        .put("result", "already_watching")
                )
                return@launch
            }
            val (outcome, service) = awaitService()
            if (service == null) {
                if (!enabled) {
                    watchEnabledCached = false
                    hotspotOnCached = false
                    stopPollLoop()
                    syncFgs()
                }
                val degraded = degradedObject(outcome)
                call.resolve(
                    degraded.put("enabled", false).put("callbackLive", false)
                        .put("result", outcome ?: "refused")
                )
                return@launch
            }
            try {
                if (enabled) {
                    val wasEnabled = watchEnabledCached
                    val parsed = JSONObject(service.startWatch())
                    val result = parsed.optString("result", "")
                    val live = parsed.optBoolean("callbackLive", false)
                    val out = JSObject().put("enabled", live).put("callbackLive", live).put("result", result)
                    val cap = parsed.opt("capability")
                    if (cap is JSONObject) {
                        val capJs = JSObject()
                        for (k in cap.keys()) capJs.put(k, cap.get(k))
                        out.put("capability", capJs)
                    }
                    if (result == "refused") {
                        out.put("error", parsed.optString("error", ""))
                        watchEnabledCached = false
                    } else if (result == "already_watching" && wasEnabled) {
                        // No real transition: leave tracker and loop untouched.
                        watchEnabledCached = true
                    } else {
                        // Real transition (registered, or already_watching with no
                        // cached enable state): reset tracker, (re)start loop/FGS.
                        watchEnabledCached = true
                        synchronized(alertTracker) { alertTracker.clear() }
                        hotspotOnCached = snapshotHotspotFields(service).first == "on"
                        syncFgs()
                        startPollLoop()
                    }
                    call.resolve(out)
                } else {
                    watchEnabledCached = false
                    hotspotOnCached = false
                    stopPollLoop()
                    syncFgs()
                    val parsed = JSONObject(service.stopWatch())
                    call.resolve(
                        JSObject().put("enabled", false).put("callbackLive", false)
                            .put("result", parsed.optString("result", "stopped"))
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "setWatchEnabled failed: ${exactError(e)}")
                call.resolve(
                    JSObject().put("enabled", false).put("callbackLive", false)
                        .put("result", "refused").put("error", exactError(e))
                )
            }
        }
    }

    /**
     * Opens the system hotspot/tethering settings screen.
     * Verified against the android-37 stub: Settings.ACTION_TETHER_SETTINGS is
     * NOT in the public stub, so the literal "android.settings.WIFI_AP_SETTINGS"
     * is tried first, then Settings.ACTION_SETTINGS, then exact refusal.
     */
    @PluginMethod
    fun openHotspotSettings(call: PluginCall) {
        val candidates = listOf(
            "android.settings.WIFI_AP_SETTINGS",
            android.provider.Settings.ACTION_SETTINGS
        )
        var lastError: Exception? = null
        for (action in candidates) {
            try {
                val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                Log.i(TAG, "openHotspotSettings via $action")
                call.resolve(JSObject().put("ok", true).put("intent", action))
                return
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "openHotspotSettings $action failed: ${exactError(e)}")
            }
        }
        call.resolve(
            JSObject().put("ok", false).put("intent", "none")
                .put("error", lastError?.let { exactError(it) } ?: "no settings intent available")
        )
    }

    /** UI truth for watch state: plugin fields + live service snapshot. */
    @PluginMethod
    fun getWatchState(call: PluginCall) {
        var callbackLive = false
        try {
            val svc = phmService
            if (svc != null && svc.asBinder().pingBinder()) {
                callbackLive = JSONObject(svc.snapshot()).optBoolean("callbackLive", false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "getWatchState snapshot failed: ${exactError(e)}")
        }
        call.resolve(
            JSObject().put("enabled", watchEnabledCached)
                .put("callbackLive", callbackLive)
                .put("backgroundOn", fgsRunning)
        )
    }

    @PluginMethod
    fun getPermissionStatus(call: PluginCall) {
        val running = shizukuRunningSafe()
        val granted = running && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        call.resolve(JSObject().put("shizukuRunning", running).put("granted", granted))
    }
}
