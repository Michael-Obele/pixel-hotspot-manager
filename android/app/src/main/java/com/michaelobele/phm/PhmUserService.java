package com.michaelobele.phm;

import android.content.Context;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.Keep;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.MulticastSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Product Shizuku user service (runs in the Shizuku server process, shell uid).
 * Loaded by the Shizuku server from this APK by class name; the public no-arg
 * constructor is required, the @Keep Context constructor is used when the
 * server provides one (API v13). All methods return JSON text.
 *
 * SoftApCallback watch, ARP reads, reverse-DNS enrichment, and SoftApConfiguration
 * blocked-list block/unblock. The only process command is cat /proc/net/arp.
 */
public class PhmUserService extends IPhmUserService.Stub {

    private static final String TAG = "PhmSvc";

    private Context context;

    /** Required by the Shizuku server loader. */
    public PhmUserService() {
        Log.i(TAG, "PhmUserService constructed (no context)");
    }

    /** Used by the server when it can provide a package context (API v13). */
    @Keep
    public PhmUserService(Context context) {
        this.context = context;
        Log.i(TAG, "PhmUserService constructed with context: " + context);
    }

    @Override
    public void destroy() {
        Log.i(TAG, "destroy");
        System.exit(0);
    }

    private static String exactError(Throwable e) {
        Throwable cause = (e instanceof InvocationTargetException && e.getCause() != null)
                ? e.getCause() : e;
        return cause.getClass().getName() + ": " + cause.getMessage();
    }

    private static JSONObject baseResult(String result) {
        JSONObject out = new JSONObject();
        try {
            out.put("result", result);
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONObject refusedResult(Throwable e) {
        JSONObject out = baseResult("refused");
        try {
            out.put("error", exactError(e));
        } catch (JSONException ignored) {
        }
        return out;
    }

    @Override
    public String arpCat() {
        try {
            // Direct exec: this process already runs as shell uid 2000, which is
            // all the read needs. Shizuku.newProcess is NOT used here: it needs
            // the API binder, which never arrives in the user-service process
            // (measured "binder haven't been received"). The one approved
            // process command, executed directly.
            final Process process = Runtime.getRuntime().exec(new String[]{"cat", "/proc/net/arp"});
            final StringBuilder sb = new StringBuilder();
            final Exception[] readError = new Exception[1];
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                } catch (Exception e) {
                    readError[0] = e;
                }
            });
            reader.setDaemon(true);
            reader.start();
            reader.join(5000);
            if (reader.isAlive()) {
                try {
                    process.destroyForcibly();
                } catch (Throwable ignored) {
                }
                JSONObject out = baseResult("refused");
                out.put("error", "timeout after 5000ms reading cat /proc/net/arp stdout");
                return out.toString();
            }
            if (readError[0] != null) {
                return refusedResult(readError[0]).toString();
            }
            JSONObject out = baseResult("ok");
            out.put("output", sb.toString());
            Log.i(TAG, "arpCat ok: " + sb.toString().trim().split("\n").length + " lines");
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "arpCat refused: " + exactError(e));
            return refusedResult(e).toString();
        }
    }

    private static List<Method> methodsNamed(Class<?> cls, String name) {
        List<Method> out = new ArrayList<>();
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name)) out.add(m);
        }
        for (Method m : cls.getDeclaredMethods()) {
            boolean seen = false;
            for (Method existing : out) {
                if (existing.toGenericString().equals(m.toGenericString())) {
                    seen = true;
                    break;
                }
            }
            if (!seen) out.add(m);
        }
        return out;
    }

    private static String signatureOf(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getName()).append('(');
        Class<?>[] pts = m.getParameterTypes();
        for (int i = 0; i < pts.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(pts[i].getName());
        }
        sb.append(") @ ").append(m.getDeclaringClass().getName());
        return sb.toString();
    }

// ---- SoftApCallback watch (service lifetime registration) ----

    private final Object watchLock = new Object();
    private volatile boolean watching = false;
    private volatile Object watchProxy;
    private volatile Class<?> watchIface;
    private volatile Object watchWifiManager;
    private volatile ExecutorService watchExecutor;
    private volatile String watchError;
    private final List<String> bufferedEvents = Collections.synchronizedList(new ArrayList<String>());
    private volatile List<String[]> latestClients = new ArrayList<>();
    private volatile JSONObject capabilityJson;
    private volatile String latestStateSummary;
    private volatile int latestStateValue = -1;
    private volatile List<String> blockedConnecting = new ArrayList<>();

    // Passive mDNS listener (listen-only; never sends packets).
    private volatile MulticastSocket mdnsSocket;
    private volatile Thread mdnsThread;
    private volatile String mdnsState = "stopped";
    private volatile String mdnsInterfaceName;
    private static class MdnsEntry {
        String hostname;
        long atMs;
    }

    // ip -> entry, insertion-ordered, capped at 256 (oldest evicted).
    private final LinkedHashMap<String, MdnsEntry> mdnsMap = new LinkedHashMap<>();
    // callbackLive means "a callback has actually been delivered", not merely
    // "registered": false until the first event arrives after (re)registration.
    private volatile boolean firstCallbackDelivered = false;
    private volatile int latestFrequencyMhz = -1;

    private void recordWatchEvent(String summary) {
        synchronized (bufferedEvents) {
            bufferedEvents.add(summary);
            while (bufferedEvents.size() > 200) bufferedEvents.remove(0);
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        for (Method m : allMethodsDedup(target.getClass())) {
            if (m.getName().equals(name) && m.getParameterCount() == 0) {
                try {
                    m.setAccessible(true);
                    return m.invoke(target);
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    private JSONObject capabilityToJson(Object cap) {
        if (cap == null) return null;
        JSONObject out = new JSONObject();
        for (Method m : allMethodsDedup(cap.getClass())) {
            if (m.getParameterCount() != 0 || java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            String name = m.getName();
            if (!(name.startsWith("get") || name.startsWith("is") || name.startsWith("has"))) continue;
            if (isRedactedGetter(name)) continue;
            try {
                m.setAccessible(true);
                Object v = m.invoke(cap);
                out.put(name, v == null ? JSONObject.NULL : stringifyConfigValue(v));
            } catch (Exception e) {
                try { out.put(name, "error: " + exactError(e)); } catch (JSONException ignored) {}
            }
        }
        return out;
    }

    private void handleWatchCallback(Method method, Object[] args) {
        StringBuilder sb = new StringBuilder();
        sb.append(method.getName()).append('(');
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append(args[i] == null ? "null" : args[i].toString());
            }
        }
        sb.append(')');
        String summary = sb.toString();
        firstCallbackDelivered = true;
        recordWatchEvent(summary);
        Log.i(TAG, "SoftApCallback event: " + summary);
        // Track the latest live frequency from any callback argument that
        // carries one (SoftApInfo-style objects), for band derivation.
        if (args != null) {
            for (Object a : args) {
                if (a == null || a instanceof List) continue;
                Object freq = invokeNoArg(a, "getFrequency");
                if (freq == null) freq = invokeNoArg(a, "getFrequencyMhz");
                if (freq instanceof Number && ((Number) freq).intValue() > 0) {
                    latestFrequencyMhz = ((Number) freq).intValue();
                }
            }
        }
        String name = method.getName();
        if (name.equals("onConnectedClientsChanged") && args != null && args.length > 0 && args[0] instanceof List) {
            List<String[]> clients = new ArrayList<>();
            for (Object client : (List<?>) args[0]) {
                if (client == null) continue;
                Object macObj = invokeNoArg(client, "getMacAddress");
                if (macObj == null) {
                    for (Method m : allMethodsDedup(client.getClass())) {
                        if (m.getParameterCount() == 0 && m.getName().toLowerCase(Locale.ROOT).contains("mac")) {
                            macObj = invokeNoArg(client, m.getName());
                            if (macObj != null) break;
                        }
                    }
                }
                Object apObj = invokeNoArg(client, "getApInstanceIdentifier");
                String mac = macObj == null ? "unknown" : macObj.toString();
                String ap = apObj == null ? "" : apObj.toString();
                clients.add(new String[]{mac, ap});
            }
            latestClients = clients;
        } else if (name.equals("onCapabilitiesChanged") && args != null && args.length > 0) {
            capabilityJson = capabilityToJson(args[0]);
        } else if (name.equals("onStateChanged")) {
            latestStateSummary = summary;
            if (args != null && args.length > 0 && args[0] instanceof Number) {
                latestStateValue = ((Number) args[0]).intValue();
            }
        } else if (name.toLowerCase(Locale.ROOT).contains("block")) {
            List<String> blocked = new ArrayList<>();
            if (args != null) {
                for (Object a : args) blocked.add(a == null ? "null" : a.toString());
            }
            blockedConnecting = blocked;
        }
    }

    private NetworkInterface resolveSoftApInterface() {
        try {
            java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String[] preferred = {"ap_br_wlan2"};
            List<NetworkInterface> all = new ArrayList<>();
            while (ifaces != null && ifaces.hasMoreElements()) all.add(ifaces.nextElement());
            for (String name : preferred) {
                for (NetworkInterface ni : all) {
                    if (ni.getName().equals(name)) return ni;
                }
            }
            for (NetworkInterface ni : all) {
                String n = ni.getName().toLowerCase(Locale.ROOT);
                if (n.startsWith("ap_") || n.startsWith("swlan") || n.contains("_ap_")) return ni;
            }
        } catch (Exception e) {
            Log.w(TAG, "SoftAP interface resolution failed: " + exactError(e));
        }
        return null;
    }

    private void startMdnsListener() {
        MulticastSocket socket = null;
        try {
            socket = new MulticastSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress("0.0.0.0", 5353));
            NetworkInterface iface = resolveSoftApInterface();
            InetAddress group = InetAddress.getByName("224.0.0.251");
            InetSocketAddress groupAddr = new InetSocketAddress(group, 5353);
            if (iface != null) {
                socket.joinGroup(groupAddr, iface);
                mdnsInterfaceName = iface.getName();
            } else {
                NetworkInterface fallback = null;
                java.util.Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface ni = ifaces.nextElement();
                    try {
                        if (ni.isUp() && ni.supportsMulticast()) {
                            fallback = ni;
                            break;
                        }
                    } catch (Exception ignored) {
                    }
                }
                socket.joinGroup(groupAddr, fallback);
                mdnsInterfaceName = fallback != null ? fallback.getName() : "default";
            }
            mdnsSocket = socket;
            mdnsState = "listening";
            final MulticastSocket boundSocket = socket;
            Thread thread = new Thread(() -> mdnsLoop(boundSocket), "phm-mdns");
            thread.setDaemon(true);
            mdnsThread = thread;
            thread.start();
            Log.i(TAG, "mDNS listener listening on interface " + mdnsInterfaceName);
        } catch (Exception e) {
            mdnsState = "unavailable:" + exactError(e);
            Log.w(TAG, "mDNS listener unavailable: " + exactError(e));
            try {
                // Close the LOCAL instance: if joinGroup threw after bind, the
                // field was never assigned and the bound socket would leak.
                if (socket != null) socket.close();
                if (mdnsSocket != null && mdnsSocket != socket) mdnsSocket.close();
            } catch (Exception ignored) {
            }
            mdnsSocket = null;
            mdnsThread = null;
        }
    }

    private void stopMdnsListener() {
        MulticastSocket socket = mdnsSocket;
        mdnsSocket = null;
        mdnsState = "stopped";
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        Thread thread = mdnsThread;
        mdnsThread = null;
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Log.i(TAG, "mDNS listener stopped");
    }

    private void mdnsLoop(MulticastSocket socket) {
        byte[] buffer = new byte[65535];
        while (!socket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
            } catch (Exception e) {
                if (socket.isClosed()) break;
                Log.w(TAG, "mDNS receive failed: " + exactError(e));
                continue;
            }
            try {
                parseMdnsMessage(packet.getData(), packet.getOffset(), packet.getLength());
            } catch (Exception e) {
                // Malformed packets are skipped; never throw past the thread.
                Log.w(TAG, "mDNS parse skipped malformed packet: " + exactError(e));
            }
        }
    }

    private static int u16(byte[] data, int off) {
        return ((data[off] & 0xff) << 8) | (data[off + 1] & 0xff);
    }

    /** Reads a (possibly compressed) DNS name. Returns {name, nextOffset}. */
    private static String[] readDnsName(byte[] data, int off, int end) {
        StringBuilder sb = new StringBuilder();
        int pos = off;
        int next = -1;
        int jumps = 0;
        boolean malformed = false;
        boolean terminated = false;
        while (pos < end) {
            int len = data[pos] & 0xff;
            if (len == 0) {
                terminated = true;
                if (next < 0) next = pos + 1;
                break;
            }
            if ((len & 0xc0) == 0xc0) {
                if (pos + 1 >= end) {
                    malformed = true;
                    break;
                }
                int target = ((len & 0x3f) << 8) | (data[pos + 1] & 0xff);
                if (next < 0) next = pos + 2;
                if (++jumps > 128 || target >= end) {
                    malformed = true;
                    break;
                }
                pos = target;
                continue;
            }
            if (len > 63 || pos + 1 + len > end) {
                malformed = true;
                break;
            }
            for (int i = 0; i < len; i++) {
                sb.append((char) (data[pos + 1 + i] & 0xff));
            }
            sb.append('.');
            pos += 1 + len;
        }
        // Any malformed break (oversized label, bad/truncated pointer, jump
        // cap, or running off the end without a terminator) invalidates the
        // whole name: return the empty marker so callers skip this record
        // entirely instead of storing a truncated hostname.
        if (malformed || !terminated) {
            return new String[]{"", String.valueOf(next < 0 ? pos : next)};
        }
        String name = sb.toString();
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        return new String[]{name, String.valueOf(next < 0 ? pos : next)};
    }

    private static String normalizeMdnsName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".local")) n = n.substring(0, n.length() - 6);
        return n;
    }

    private void recordMdns(String ip, String ownerName) {
        String hostname = normalizeMdnsName(ownerName);
        if (hostname.isEmpty()) return;
        synchronized (mdnsMap) {
            MdnsEntry entry = mdnsMap.get(ip);
            if (entry == null) {
                entry = new MdnsEntry();
                mdnsMap.put(ip, entry);
            }
            entry.hostname = hostname;
            entry.atMs = System.currentTimeMillis();
            while (mdnsMap.size() > 256) {
                String eldest = mdnsMap.keySet().iterator().next();
                mdnsMap.remove(eldest);
            }
        }
    }

    private void parseMdnsMessage(byte[] data, int offset, int length) {
        int end = offset + length;
        if (length < 12) return;
        int qd = u16(data, offset + 4);
        int an = u16(data, offset + 6);
        int ns = u16(data, offset + 8);
        int ar = u16(data, offset + 10);
        int pos = offset + 12;
        for (int i = 0; i < qd; i++) {
            String[] name = readDnsName(data, pos, end);
            if (name[0].isEmpty()) return;
            pos = Integer.parseInt(name[1]);
            if (pos + 4 > end) return;
            pos += 4;
        }
        int records = an + ns + ar;
        for (int i = 0; i < records; i++) {
            String[] owner = readDnsName(data, pos, end);
            if (owner[0].isEmpty()) return;
            pos = Integer.parseInt(owner[1]);
            if (pos + 10 > end) return;
            int type = u16(data, pos);
            int rdlen = u16(data, pos + 8);
            int rdata = pos + 10;
            if (rdata + rdlen > end) return;
            if (type == 1 && rdlen == 4) {
                String ip = (data[rdata] & 0xff) + "." + (data[rdata + 1] & 0xff) + "."
                        + (data[rdata + 2] & 0xff) + "." + (data[rdata + 3] & 0xff);
                recordMdns(ip, owner[0]);
            } else if (type == 28 && rdlen == 16) {
                StringBuilder sb = new StringBuilder();
                for (int j = 0; j < 16; j += 2) {
                    if (j > 0) sb.append(':');
                    sb.append(Integer.toHexString(((data[rdata + j] & 0xff) << 8) | (data[rdata + j + 1] & 0xff)));
                }
                recordMdns(sb.toString(), owner[0]);
            }
            // PTR (12) and others: parsed for bounds only; host->IP facts come
            // exclusively from A/AAAA records above.
            pos = rdata + rdlen;
        }
    }

    private String freshMdnsHostname(String ip) {
        synchronized (mdnsMap) {
            MdnsEntry entry = mdnsMap.get(ip);
            if (entry == null) return null;
            if (System.currentTimeMillis() - entry.atMs > 600_000) return null;
            return entry.hostname;
        }
    }

    private JSONObject mdnsSnapshotJson() {
        JSONObject mdns = new JSONObject();
        long now = System.currentTimeMillis();
        try {
            mdns.put("state", mdnsState);
            mdns.put("interface", mdnsInterfaceName == null ? JSONObject.NULL : mdnsInterfaceName);
            JSONArray entries = new JSONArray();
            synchronized (mdnsMap) {
                for (java.util.Map.Entry<String, MdnsEntry> e : mdnsMap.entrySet()) {
                    JSONObject row = new JSONObject();
                    row.put("ip", e.getKey());
                    row.put("hostname", e.getValue().hostname);
                    row.put("ageSeconds", (now - e.getValue().atMs) / 1000);
                    entries.put(row);
                }
            }
            mdns.put("entries", entries);
        } catch (JSONException ignored) {
        }
        return mdns;
    }

    private JSONObject softApInfoJson() {
        SoftApConfigRead read = getLiveSoftApConfig();
        if (read.config == null) return null;
        JSONObject info = new JSONObject();
        try {
            info.put("configSource", read.source);
            Object ssid = invokeNoArg(read.config, "getSsid");
            info.put("ssid", ssid == null ? JSONObject.NULL : ssid.toString());
            Object sec = invokeNoArg(read.config, "getSecurityType");
            if (sec != null) info.put("securityType", sec.toString());
            Object channels = invokeNoArg(read.config, "getChannels");
            int freqFromChannels = -1;
            if (channels != null) {
                String dump = stringifyConfigValue(channels);
                info.put("channels", dump);
                // Fallback frequency only: derive from the lowest channel number.
                // (Config band hints such as getBand/getBands are never consulted:
                // they measured wrong against the live 5805 MHz AP.)
                try {
                    Method sizeM = channels.getClass().getMethod("size");
                    Method valueAtM = channels.getClass().getMethod("valueAt", int.class);
                    int size = (Integer) sizeM.invoke(channels);
                    // getChannels maps band -> channel; value 0 means auto. Only
                    // positive channel values may derive a frequency — all-zero
                    // (auto) stays unknown instead of guessing from the band key.
                    int primary = Integer.MAX_VALUE;
                    for (int i = 0; i < size; i++) {
                        int channel = (Integer) valueAtM.invoke(channels, i);
                        if (channel > 0) primary = Math.min(primary, channel);
                    }
                    if (primary != Integer.MAX_VALUE) {
                        if (primary == 14) freqFromChannels = 2484;
                        else if (primary >= 1 && primary <= 13) freqFromChannels = 2407 + primary * 5;
                        else if (primary >= 32 && primary <= 177) freqFromChannels = 5000 + primary * 5;
                        else if (primary >= 1 && primary <= 233) freqFromChannels = 5955 + primary * 5;
                    }
                } catch (Exception ignored) {
                }
            }
            // Derivation order: live callback frequency wins; config channels are
            // only a fallback. Band label always derives from the chosen frequency.
            int freq = latestFrequencyMhz > 0 ? latestFrequencyMhz : freqFromChannels;
            if (freq > 0) {
                info.put("frequencyMhz", freq);
                info.put("frequencySource", latestFrequencyMhz > 0 ? "callbackSoftApInfo" : "configChannels");
                info.put("band", freq >= 5925 ? "6 GHz" : freq >= 4900 ? "5 GHz" : "2.4 GHz");
            } else {
                // Honest unknown: no live frequency and config channels are auto
                // (all zero) or absent — report no band/frequency guess at all.
                info.put("frequencySource", "none");
            }
            Object hidden = invokeNoArg(read.config, "isHiddenSsid");
            if (hidden != null) info.put("hiddenSsid", hidden.toString());
        } catch (JSONException ignored) {
        }
        return info;
    }

    @Override
    public String startWatch() {
        synchronized (watchLock) {
            if (watching) {
                JSONObject out = baseResult("already_watching");
                try {
                    out.put("callbackLive", firstCallbackDelivered);
                    out.put("capability", capabilityJson == null ? JSONObject.NULL : capabilityJson);
                } catch (JSONException ignored) {
                }
                return out.toString();
            }
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Class<?> iface = null;
                String[] ifaceNames = {
                        "android.net.wifi.WifiManager$SoftApCallback",
                        "android.net.wifi.SoftApCallback"
                };
                Exception lastError = null;
                for (String n : ifaceNames) {
                    try {
                        iface = Class.forName(n);
                        break;
                    } catch (Exception e) {
                        lastError = e;
                    }
                }
                if (iface == null) {
                    throw new IllegalStateException("SoftApCallback interface class not found: "
                            + exactError(lastError != null ? lastError : new IllegalStateException("unknown")));
                }
                final Class<?> callbackIface = iface;
                if (context == null) {
                    throw new IllegalStateException(
                            "no Context available in user service (server did not use the Context constructor)");
                }
                Object wm = context.getSystemService(Context.WIFI_SERVICE);
                if (wm == null) throw new IllegalStateException("WifiManager service unavailable");
                Method registerMethod = null;
                for (Method m : allMethodsDedup(wm.getClass())) {
                    if (!m.getName().equals("registerSoftApCallback")) continue;
                    for (Class<?> pt : m.getParameterTypes()) {
                        if (pt == callbackIface || pt.isAssignableFrom(callbackIface)) {
                            registerMethod = m;
                            break;
                        }
                    }
                    if (registerMethod != null) break;
                }
                if (registerMethod == null) {
                    throw new IllegalStateException("no registerSoftApCallback method accepting " + callbackIface.getName());
                }
                InvocationHandler handler = (p, method, callArgs) -> {
                    handleWatchCallback(method, callArgs);
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                };
                Object proxy = Proxy.newProxyInstance(callbackIface.getClassLoader(),
                        new Class<?>[]{callbackIface}, handler);
                Object[] callArgs = new Object[registerMethod.getParameterCount()];
                Class<?>[] pts = registerMethod.getParameterTypes();
                for (int i = 0; i < pts.length; i++) {
                    if (pts[i] == callbackIface || pts[i].isAssignableFrom(callbackIface)) {
                        callArgs[i] = proxy;
                    } else if (java.util.concurrent.Executor.class.isAssignableFrom(pts[i])) {
                        callArgs[i] = executor;
                    } else if (pts[i] == android.os.Handler.class) {
                        callArgs[i] = new android.os.Handler(android.os.Looper.getMainLooper());
                    } else {
                        throw new IllegalStateException("unsupported parameter type " + pts[i].getName()
                                + " in " + signatureOf(registerMethod));
                    }
                }
                registerMethod.setAccessible(true);
                registerMethod.invoke(wm, callArgs);
                watchProxy = proxy;
                watchIface = callbackIface;
                watchWifiManager = wm;
                watchExecutor = executor;
                watching = true;
                watchError = null;
                startMdnsListener();
                Log.i(TAG, "watch registered via " + signatureOf(registerMethod));
                long deadline = System.currentTimeMillis() + 3000;
                while (capabilityJson == null && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                JSONObject out = baseResult("registered");
                out.put("callbackLive", firstCallbackDelivered);
                out.put("capability", capabilityJson == null ? JSONObject.NULL : capabilityJson);
                out.put("methodTried", signatureOf(registerMethod));
                out.put("interfaceClass", callbackIface.getName());
                return out.toString();
            } catch (Exception e) {
                executor.shutdown();
                watching = false;
                watchError = exactError(e);
                Log.w(TAG, "startWatch refused: " + watchError);
                JSONObject out = refusedResult(e);
                try {
                    out.put("callbackLive", false);
                } catch (JSONException ignored) {
                }
                return out.toString();
            }
        }
    }

    @Override
    public String stopWatch() {
        synchronized (watchLock) {
            if (!watching) {
                // Unconditional: an orphaned listener (e.g. from a failed start)
                // must not survive until process death.
                stopMdnsListener();
                JSONObject out = baseResult("not_watching");
                try {
                    out.put("callbackLive", false);
                } catch (JSONException ignored) {
                }
                return out.toString();
            }
            try {
                if (watchWifiManager != null && watchProxy != null && watchIface != null) {
                    for (Method m : allMethodsDedup(watchWifiManager.getClass())) {
                        if (!m.getName().equals("unregisterSoftApCallback")) continue;
                        Object[] ua = new Object[m.getParameterCount()];
                        boolean fits = true;
                        for (int i = 0; i < m.getParameterCount(); i++) {
                            if (m.getParameterTypes()[i].isAssignableFrom(watchIface)) {
                                ua[i] = watchProxy;
                            } else {
                                fits = false;
                                break;
                            }
                        }
                        if (!fits) continue;
                        m.setAccessible(true);
                        m.invoke(watchWifiManager, ua);
                        Log.i(TAG, "watch unregistered via " + signatureOf(m));
                        break;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "unregisterSoftApCallback failed: " + exactError(e));
            }
            stopMdnsListener();
            watching = false;
            watchProxy = null;
            if (watchExecutor != null) watchExecutor.shutdown();
            watchExecutor = null;
            latestClients = new ArrayList<>();
            blockedConnecting = new ArrayList<>();
            // Hygiene: no stale capability/state/error survives a stop; the next
            // start reports callbackLive=false until a fresh delivery arrives.
            capabilityJson = null;
            latestStateSummary = null;
            latestStateValue = -1;
            watchError = null;
            firstCallbackDelivered = false;
            latestFrequencyMhz = -1;
            JSONObject out = baseResult("stopped");
            try {
                out.put("callbackLive", false);
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
    }

    @Override
    public String snapshot() {
        List<String> drained;
        synchronized (bufferedEvents) {
            drained = new ArrayList<>(bufferedEvents);
            bufferedEvents.clear();
        }
        JSONObject out = baseResult("ok");
        try {
            out.put("callbackLive", watching && firstCallbackDelivered);
            out.put("mdns", mdnsSnapshotJson());
            // AP on/off source of truth independent of callback delivery:
            // isWifiApEnabled is not in the public stub (javap-verified against
            // android-37), so it is invoked reflectively on the WifiManager.
            Boolean apEnabled = null;
            String apEnabledError = null;
            try {
                Object wm = wifiManagerInstance();
                if (wm == null) throw new IllegalStateException("WifiManager unavailable (no context)");
                Method m = null;
                for (Method candidate : allMethodsDedup(wm.getClass())) {
                    if (candidate.getName().equals("isWifiApEnabled") && candidate.getParameterCount() == 0) {
                        m = candidate;
                        break;
                    }
                }
                if (m == null) throw new NoSuchMethodException("isWifiApEnabled() not found on " + wm.getClass().getName());
                m.setAccessible(true);
                Object enabled = m.invoke(wm);
                apEnabled = enabled instanceof Boolean ? (Boolean) enabled : null;
                if (apEnabled == null) {
                    apEnabledError = "isWifiApEnabled returned non-boolean: " + enabled;
                }
            } catch (Exception e) {
                apEnabledError = exactError(e);
            }
            out.put("apEnabled", apEnabled == null ? JSONObject.NULL : apEnabled);
            if (apEnabledError != null) out.put("apEnabledError", apEnabledError);
            JSONArray clients = new JSONArray();
            for (String[] pair : latestClients) {
                JSONObject c = new JSONObject();
                c.put("mac", pair[0]);
                c.put("apInstance", pair[1]);
                clients.put(c);
            }
            out.put("clients", clients);
            out.put("capability", capabilityJson == null ? JSONObject.NULL : capabilityJson);
            JSONObject info = softApInfoJson();
            out.put("softApInfo", info == null ? JSONObject.NULL : info);
            if (latestStateSummary != null) {
                JSONObject sc = new JSONObject();
                sc.put("summary", latestStateSummary);
                if (latestStateValue >= 0) sc.put("state", latestStateValue);
                out.put("stateChanged", sc);
            } else {
                out.put("stateChanged", JSONObject.NULL);
            }
            JSONArray blocked = new JSONArray();
            for (String b : blockedConnecting) blocked.put(b);
            out.put("blockedConnecting", blocked);
            JSONArray events = new JSONArray();
            for (String ev : drained) events.put(ev);
            out.put("events", events);
            if (watchError != null) out.put("watchError", watchError);
        } catch (JSONException e) {
            return refusedResult(e).toString();
        }
        return out.toString();
    }

    @Override
    public String enrich(String ip) {
        String hostname = "";
        String source = "";
        // Precedence: fresh mDNS map hit first, then reverse DNS.
        String mdnsHit = freshMdnsHostname(ip);
        if (mdnsHit != null && !mdnsHit.isEmpty()) {
            JSONObject mdnsOut = baseResult("ok");
            try {
                mdnsOut.put("ip", ip);
                mdnsOut.put("hostname", mdnsHit);
                mdnsOut.put("source", "mdns");
            } catch (JSONException ignored) {
            }
            return mdnsOut.toString();
        }
        try {
            java.util.concurrent.ExecutorService ex = Executors.newSingleThreadExecutor();
            try {
                java.util.concurrent.Future<String> future = ex.submit(() -> {
                    try {
                        String h = java.net.InetAddress.getByName(ip).getCanonicalHostName();
                        return (h == null || h.equals(ip)) ? "" : h;
                    } catch (Exception e) {
                        return "";
                    }
                });
                String h = future.get(400, java.util.concurrent.TimeUnit.MILLISECONDS);
                hostname = h == null ? "" : h;
            } catch (Exception e) {
                hostname = "";
            } finally {
                ex.shutdownNow();
            }
        } catch (Exception ignored) {
            hostname = "";
        }
        source = hostname.isEmpty() ? "" : "reverse_dns";
        JSONObject out = baseResult("ok");
        try {
            out.put("ip", ip);
            out.put("hostname", hostname);
            out.put("source", source);
        } catch (JSONException ignored) {
        }
        return out.toString();
    }

    private static boolean nameMatches(String methodName) {
        String n = methodName.toLowerCase(Locale.ROOT);
        return n.contains("disconnect") || n.contains("force") || n.contains("client")
                || n.contains("block") || n.contains("deny") || n.contains("softap");
    }

    private static void appendMethods(JSONArray arr, String where, Method[] methods) throws JSONException {
        for (Method m : methods) {
            if (!nameMatches(m.getName())) continue;
            JSONObject o = new JSONObject();
            o.put("where", where);
            o.put("name", m.getName());
            JSONArray params = new JSONArray();
            for (Class<?> pt : m.getParameterTypes()) params.put(pt.getName());
            o.put("parameters", params);
            o.put("declaringClass", m.getDeclaringClass().getName());
            o.put("signature", signatureOf(m));
            arr.put(o);
        }
    }

    // Stub/interface class names in resolution order. The com.android.internal
    // name does not exist on this build (measured ClassNotFoundException);
    // android.net.wifi is the candidate that must be verified on device.
    private static final String[] IWIFI_STUB_NAMES = {
            "android.net.wifi.IWifiManager$Stub",
            "com.android.internal.net.wifi.IWifiManager$Stub"
    };
    private static final String[] IWIFI_IFACE_NAMES = {
            "android.net.wifi.IWifiManager",
            "com.android.internal.net.wifi.IWifiManager"
    };

    private static volatile String resolvedIWifiManagerStubClass;

    private static Class<?> resolveIWifiManagerStub() throws Exception {
        Exception lastError = null;
        for (String name : IWIFI_STUB_NAMES) {
            try {
                Class<?> stub = Class.forName(name);
                resolvedIWifiManagerStubClass = name;
                return stub;
            } catch (Exception e) {
                lastError = e;
                Log.w(TAG, "IWifiManager stub not found: " + name + " (" + exactError(e) + ")");
            }
        }
        throw new IllegalStateException("no IWifiManager$Stub class resolved; tried "
                + String.join(", ", IWIFI_STUB_NAMES) + "; last error: "
                + exactError(lastError != null ? lastError : new IllegalStateException("unknown")));
    }

    private static Class<?> resolveIWifiManagerInterface() throws Exception {
        Exception lastError = null;
        for (String name : IWIFI_IFACE_NAMES) {
            try {
                return Class.forName(name);
            } catch (Exception e) {
                lastError = e;
            }
        }
        throw new IllegalStateException("no IWifiManager interface class resolved; tried "
                + String.join(", ", IWIFI_IFACE_NAMES) + "; last error: "
                + exactError(lastError != null ? lastError : new IllegalStateException("unknown")));
    }

    private static List<Method> dedupMethods(Method[] a, Method[] b) {
        java.util.LinkedHashMap<String, Method> bySignature = new java.util.LinkedHashMap<>();
        for (Method m : a) bySignature.putIfAbsent(signatureKey(m), m);
        for (Method m : b) bySignature.putIfAbsent(signatureKey(m), m);
        return new ArrayList<>(bySignature.values());
    }

    private static String signatureKey(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getName()).append('(');
        for (Class<?> pt : m.getParameterTypes()) sb.append(pt.getName()).append(',');
        sb.append(')');
        return sb.toString();
    }

    private static Object wifiManagerBinder() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, "wifi");
        if (binder == null) throw new IllegalStateException("ServiceManager.getService(\"wifi\") returned null");
        Class<?> stub = resolveIWifiManagerStub();
        Method asInterface = stub.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, binder);
    }

    private static Object buildMacAddress(String mac) throws Exception {
        Class<?> macAddress = Class.forName("android.net.MacAddress");
        Method fromString = macAddress.getMethod("fromString", String.class);
        return fromString.invoke(null, mac);
    }

    private static byte[] macBytes(String mac) {
        String[] parts = mac.split(":");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    // ---- SoftApConfiguration blocked-list handling (all reflective; the public
    // stub exposes no get/setSoftApConfiguration and no blocked-list surface) ----

    private static class SoftApConfigRead {
        Object config;
        String source;
        String error;
        String packageArg;
    }

    private static class SoftApConfigWrite {
        Object rawReturn;
        String source;
        String error;
        String packageArg;
    }

    // The user-service process runs as shell uid 2000; the wifi service verifies
    // package-to-uid ownership, so binder calls must attribute com.android.shell
    // (delta-app prior art), not our app package.
    private static final String SHELL_PACKAGE = "com.android.shell";

    private static List<Method> allMethodsDedup(Class<?> cls) {
        return dedupMethods(cls.getMethods(), cls.getDeclaredMethods());
    }

    private Object wifiManagerInstance() {
        if (context == null) return null;
        try {
            return context.getSystemService(Context.WIFI_SERVICE);
        } catch (Exception e) {
            Log.w(TAG, "WifiManager unavailable: " + exactError(e));
            return null;
        }
    }

    private SoftApConfigRead getLiveSoftApConfig() {
        SoftApConfigRead read = new SoftApConfigRead();
        List<String> errors = new ArrayList<>();
        Object wm = wifiManagerInstance();
        if (wm != null) {
            for (Method m : allMethodsDedup(wm.getClass())) {
                if (!m.getName().equals("getSoftApConfiguration") || m.getParameterCount() != 0) continue;
                try {
                    m.setAccessible(true);
                    Object config = m.invoke(wm);
                    if (config != null) {
                        read.config = config;
                        read.source = "WifiManager.getSoftApConfiguration";
                        return read;
                    }
                    errors.add("WifiManager.getSoftApConfiguration returned null");
                } catch (Exception e) {
                    errors.add("WifiManager.getSoftApConfiguration: " + exactError(e));
                }
            }
        }
        try {
            Object binder = wifiManagerBinder();
            Class<?> iface = resolveIWifiManagerInterface();
            for (Method m : allMethodsDedup(iface)) {
                if (!m.getName().equals("getSoftApConfiguration")) continue;
                // Binder signature may take a package argument: attribute the shell uid.
                Object[] readArgs;
                String readPkg = null;
                if (m.getParameterCount() == 0) {
                    readArgs = new Object[0];
                } else if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == String.class) {
                    readPkg = SHELL_PACKAGE;
                    readArgs = new Object[]{SHELL_PACKAGE};
                } else {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    Object config = m.invoke(binder, readArgs);
                    if (config != null) {
                        read.config = config;
                        read.source = "IWifiManager.getSoftApConfiguration";
                        read.packageArg = readPkg;
                        return read;
                    }
                    errors.add("IWifiManager.getSoftApConfiguration returned null");
                } catch (Exception e) {
                    errors.add("IWifiManager.getSoftApConfiguration: " + exactError(e));
                }
            }
            if (errors.isEmpty()) errors.add("no no-arg getSoftApConfiguration method on WifiManager or IWifiManager");
        } catch (Exception e) {
            errors.add("IWifiManager resolution: " + exactError(e));
        }
        read.error = String.join(" | ", errors);
        return read;
    }

    private SoftApConfigWrite setLiveSoftApConfig(Object config) {
        SoftApConfigWrite write = new SoftApConfigWrite();
        List<String> errors = new ArrayList<>();
        String pkg = context == null ? getContextPackageName() : context.getPackageName();
        Object wm = wifiManagerInstance();
        if (wm != null) {
            for (Method m : allMethodsDedup(wm.getClass())) {
                if (!m.getName().equals("setSoftApConfiguration") || m.getParameterCount() == 0
                        || m.getParameterCount() > 2) continue;
                Object[] args = buildSetConfigArgs(m, config, pkg);
                if (args == null) {
                    errors.add("WifiManager.setSoftApConfiguration unsupported signature: " + signatureOf(m));
                    continue;
                }
                write.packageArg = pkg;
                try {
                    m.setAccessible(true);
                    write.rawReturn = m.invoke(wm, args);
                    write.source = "WifiManager.setSoftApConfiguration";
                    return write;
                } catch (Exception e) {
                    errors.add("WifiManager.setSoftApConfiguration: " + exactError(e));
                }
            }
        }
        try {
            Object binder = wifiManagerBinder();
            Class<?> iface = resolveIWifiManagerInterface();
            for (Method m : allMethodsDedup(iface)) {
                if (!m.getName().equals("setSoftApConfiguration") || m.getParameterCount() == 0
                        || m.getParameterCount() > 2) continue;
                // Binder path attributes the shell uid's own package: the wifi
                // service rejects our app package from uid 2000 (measured).
                Object[] args = buildSetConfigArgs(m, config, SHELL_PACKAGE);
                if (args == null) {
                    errors.add("IWifiManager.setSoftApConfiguration unsupported signature: " + signatureOf(m));
                    continue;
                }
                write.packageArg = SHELL_PACKAGE;
                try {
                    m.setAccessible(true);
                    write.rawReturn = m.invoke(binder, args);
                    write.source = "IWifiManager.setSoftApConfiguration";
                    return write;
                } catch (Exception e) {
                    errors.add("IWifiManager.setSoftApConfiguration: " + exactError(e));
                }
            }
            if (errors.isEmpty()) errors.add("no setSoftApConfiguration method on WifiManager or IWifiManager");
        } catch (Exception e) {
            errors.add("IWifiManager resolution: " + exactError(e));
        }
        write.error = String.join(" | ", errors);
        return write;
    }

    private static String getContextPackageName() {
        return "com.michaelobele.phm";
    }

    private static Object[] buildSetConfigArgs(Method m, Object config, String pkg) {
        Class<?>[] pts = m.getParameterTypes();
        Object[] args = new Object[pts.length];
        boolean sawConfig = false;
        for (int i = 0; i < pts.length; i++) {
            if (pts[i] == config.getClass()) {
                args[i] = config;
                sawConfig = true;
            } else if (pts[i] == String.class) {
                args[i] = pkg;
            } else {
                return null;
            }
        }
        return sawConfig ? args : null;
    }

    private static String stringifyConfigValue(Object value) {
        if (value == null) return "null";
        if (value instanceof List) {
            StringBuilder sb = new StringBuilder("[");
            List<?> list = (List<?>) value;
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                Object item = list.get(i);
                sb.append(item == null ? "null" : item.toString());
            }
            return sb.append(']').toString();
        }
        if (value.getClass().getName().equals("android.util.SparseIntArray")) {
            try {
                Method sizeM = value.getClass().getMethod("size");
                Method keyAtM = value.getClass().getMethod("keyAt", int.class);
                Method valueAtM = value.getClass().getMethod("valueAt", int.class);
                int size = (Integer) sizeM.invoke(value);
                StringBuilder sb = new StringBuilder("{");
                for (int i = 0; i < size; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(keyAtM.invoke(value, i)).append('=').append(valueAtM.invoke(value, i));
                }
                return sb.append('}').toString();
            } catch (Exception e) {
                return value.toString();
            }
        }
        if (value.getClass().isArray()) {
            if (value instanceof Object[]) return java.util.Arrays.toString((Object[]) value);
            if (value instanceof int[]) return java.util.Arrays.toString((int[]) value);
            if (value instanceof long[]) return java.util.Arrays.toString((long[]) value);
            if (value instanceof boolean[]) return java.util.Arrays.toString((boolean[]) value);
            return value.toString();
        }
        return value.toString();
    }

    private static boolean isRedactedGetter(String methodName) {
        String n = methodName.toLowerCase(Locale.ROOT);
        return n.contains("passphrase") || n.contains("password") || n.contains("key");
    }

    @Override
    public String softApConfigSummary() {
        SoftApConfigRead read = getLiveSoftApConfig();
        if (read.config == null) {
            JSONObject out = baseResult("refused");
            try {
                out.put("error", read.error == null ? "getSoftApConfiguration returned no config" : read.error);
                out.put("fields", new JSONArray());
            } catch (JSONException ignored) {
            }
            Log.w(TAG, "softApConfigSummary refused: " + read.error);
            return out.toString();
        }
        JSONException jsonGuard = null;
        JSONArray fields = new JSONArray();
        for (Method m : allMethodsDedup(read.config.getClass())) {
            if (m.getParameterCount() != 0 || java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            String name = m.getName();
            if (!(name.startsWith("get") || name.startsWith("is") || name.startsWith("has"))) continue;
            JSONObject field = new JSONObject();
            try {
                field.put("name", name);
                if (isRedactedGetter(name)) {
                    // Never invoked: the value is not read at all.
                    field.put("value", "[redacted]");
                } else {
                    try {
                        m.setAccessible(true);
                        field.put("value", stringifyConfigValue(m.invoke(read.config)));
                    } catch (Exception e) {
                        field.put("value", "error: " + exactError(e));
                    }
                }
                fields.put(field);
            } catch (JSONException e) {
                jsonGuard = e;
            }
        }
        JSONObject out = baseResult("ok");
        try {
            out.put("configSource", read.source);
            if (read.packageArg != null) out.put("configPackageArg", read.packageArg);
            out.put("configClass", read.config.getClass().getName());
            out.put("fields", fields);
            if (jsonGuard != null) out.put("warning", exactError(jsonGuard));
        } catch (JSONException ignored) {
        }
        Log.i(TAG, "softApConfigSummary ok via " + read.source + ": " + fields.length() + " fields (secrets redacted, not invoked)");
        return out.toString();
    }

    private static class BlockedListRead {
        List<Object> macs;
        String getterName;
        String error;
    }

    private static BlockedListRead readBlockedList(Object config) {
        BlockedListRead read = new BlockedListRead();
        List<String> errors = new ArrayList<>();
        for (Method m : allMethodsDedup(config.getClass())) {
            if (m.getParameterCount() != 0) continue;
            String n = m.getName().toLowerCase(Locale.ROOT);
            if (!n.contains("block")) continue;
            try {
                m.setAccessible(true);
                Object value = m.invoke(config);
                if (value instanceof List) {
                    read.macs = new ArrayList<>((List<?>) value);
                    read.getterName = m.getName();
                    return read;
                }
                errors.add(m.getName() + " returned non-List: " + (value == null ? "null" : value.getClass().getName()));
            } catch (Exception e) {
                errors.add(m.getName() + ": " + exactError(e));
            }
        }
        read.error = errors.isEmpty()
                ? "no blocked-list getter found on " + config.getClass().getName()
                : String.join(" | ", errors);
        return read;
    }

    private String changeBlocked(String mac, boolean add) {
        if (mac == null || !mac.trim().matches("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")) {
            JSONObject out = baseResult("invalid_argument");
            try {
                out.put("mac", mac == null ? "" : mac);
                out.put("error", "mac must be a colon-form MAC address argument, no default exists");
                out.put("applied", false);
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
        String macNorm = mac.trim().toLowerCase(Locale.ROOT);
        SoftApConfigRead read = getLiveSoftApConfig();
        if (read.config == null) {
            JSONObject out = baseResult("refused");
            try {
                out.put("mac", macNorm);
                out.put("applied", false);
                out.put("error", read.error == null ? "getSoftApConfiguration returned no config" : read.error);
            } catch (JSONException ignored) {
            }
            Log.w(TAG, (add ? "blockMac" : "unblockMac") + " refused at read: " + read.error);
            return out.toString();
        }
        BlockedListRead blocked = readBlockedList(read.config);
        if (blocked.macs == null) {
            JSONObject out = baseResult("refused");
            try {
                out.put("mac", macNorm);
                out.put("applied", false);
                out.put("configSource", read.source);
                out.put("error", "blocked list unreadable: " + blocked.error);
            } catch (JSONException ignored) {
            }
            Log.w(TAG, (add ? "blockMac" : "unblockMac") + " refused at blocked-list read: " + blocked.error);
            return out.toString();
        }
        List<Object> newList = new ArrayList<>(blocked.macs);
        boolean present = false;
        for (Object existing : newList) {
            if (existing != null && existing.toString().equalsIgnoreCase(macNorm)) {
                present = true;
                break;
            }
        }
        if (add && present) {
            JSONObject out = baseResult("already_blocked");
            try {
                out.put("mac", macNorm);
                out.put("applied", false);
                out.put("blockedCount", newList.size());
                out.put("configSource", read.source);
                out.put("blockedGetter", blocked.getterName);
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
        if (!add && !present) {
            JSONObject out = baseResult("not_blocked");
            try {
                out.put("mac", macNorm);
                out.put("applied", false);
                out.put("blockedCount", newList.size());
                out.put("configSource", read.source);
                out.put("blockedGetter", blocked.getterName);
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
        try {
            if (add) {
                newList.add(buildMacAddress(macNorm));
            } else {
                List<Object> filtered = new ArrayList<>();
                for (Object existing : newList) {
                    if (existing == null || !existing.toString().equalsIgnoreCase(macNorm)) filtered.add(existing);
                }
                newList = filtered;
            }
            Class<?> builderClass = Class.forName(read.config.getClass().getName() + "$Builder");
            Constructor<?> copyCtor = builderClass.getDeclaredConstructor(read.config.getClass());
            copyCtor.setAccessible(true);
            Object builder = copyCtor.newInstance(read.config);
            Method setBlocked = null;
            for (Method m : allMethodsDedup(builderClass)) {
                if (m.getParameterCount() != 1) continue;
                Class<?> pt = m.getParameterTypes()[0];
                if (!java.util.List.class.isAssignableFrom(pt)) continue;
                if (!m.getName().toLowerCase(Locale.ROOT).contains("block")) continue;
                setBlocked = m;
                break;
            }
            if (setBlocked == null) {
                throw new IllegalStateException(
                        "no blocked-list setter (List param, name contains block) on " + builderClass.getName());
            }
            setBlocked.setAccessible(true);
            setBlocked.invoke(builder, newList);
            Method buildMethod = builderClass.getMethod("build");
            buildMethod.setAccessible(true);
            Object newConfig = buildMethod.invoke(builder);
            SoftApConfigWrite write = setLiveSoftApConfig(newConfig);
            JSONObject out = new JSONObject();
            if (write.error != null) {
                out.put("result", "refused");
                out.put("error", write.error);
                out.put("applied", false);
                out.put("appliedVia", "none");
                if (write.packageArg != null) out.put("packageArg", write.packageArg);
            } else {
                out.put("result", "ok");
                out.put("applied", write.rawReturn instanceof Boolean ? write.rawReturn : String.valueOf(write.rawReturn));
                if (write.rawReturn instanceof Boolean) out.put("appliedRaw", write.rawReturn);
                out.put("setSource", write.source);
                out.put("appliedVia", write.source);
                if (write.packageArg != null) out.put("packageArg", write.packageArg);
            }
            out.put("mac", macNorm);
            out.put("blockedCount", newList.size());
            out.put("configSource", read.source);
            out.put("blockedGetter", blocked.getterName);
            out.put("blockedSetter", setBlocked.getName());
            Log.i(TAG, (add ? "blockMac" : "unblockMac") + " " + macNorm + " -> " + out.optString("result")
                    + " applied=" + out.opt("applied") + " count=" + newList.size()
                    + " via " + write.source);
            return out.toString();
        } catch (Exception e) {
            JSONObject out = baseResult("refused");
            try {
                out.put("mac", macNorm);
                out.put("applied", false);
                out.put("error", exactError(e));
                out.put("configSource", read.source);
            } catch (JSONException ignored) {
            }
            Log.w(TAG, (add ? "blockMac" : "unblockMac") + " refused: " + exactError(e));
            return out.toString();
        }
    }

    @Override
    public String blockMac(String mac) {
        return changeBlocked(mac, true);
    }

    @Override
    public String unblockMac(String mac) {
        return changeBlocked(mac, false);
    }

}
