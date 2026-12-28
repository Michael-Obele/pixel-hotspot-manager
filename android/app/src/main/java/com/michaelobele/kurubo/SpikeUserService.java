package com.michaelobele.kurubo;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Throwaway Shizuku user service (runs in the Shizuku server process, shell uid).
 * Loaded by the Shizuku server from this APK by class name; the public no-arg
 * constructor is required, the @Keep Context constructor is used when the
 * server provides one (API v13). All methods return JSON text.
 *
 * Trials: cat /proc/net/arp (the one approved command), SoftApCallback
 * registration from shell uid, WifiManager/IWifiManager method enumeration,
 * and a DEBUG_TRIALS-guarded force-disconnect attempt. Log only except the
 * guarded disconnect invoke path, which stays disarmed in this build.
 */
public class SpikeUserService extends ISpikeUserService.Stub {

    private static final String TAG = "KuruboSpikeSvc";

    private Context context;

    /** Required by the Shizuku server loader. */
    public SpikeUserService() {
        Log.i(TAG, "SpikeUserService constructed (no context)");
    }

    /** Used by the server when it can provide a package context (API v13). */
    @Keep
    public SpikeUserService(Context context) {
        this.context = context;
        Log.i(TAG, "SpikeUserService constructed with context: " + context);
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

    // Reflective Shizuku.newProcess: private static in API 13.1.5, invoked on
    // our own classpath. The only command ever passed is cat /proc/net/arp.
    private static Process shizukuNewProcess(String[] cmd) throws Exception {
        Class<?> shizuku = Class.forName("rikka.shizuku.Shizuku");
        Method m = shizuku.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
        m.setAccessible(true);
        return (Process) m.invoke(null, cmd, null, null);
    }

    @Override
    public String arpCat() {
        try {
            final Process process = shizukuNewProcess(new String[]{"cat", "/proc/net/arp"});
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

    @Override
    public String softApCallbackTrial() {
        final List<String> events = Collections.synchronizedList(new ArrayList<String>());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Object proxy = null;
        Method registerMethod = null;
        Method unregisterMethod = null;
        Object wifiManager = null;
        try {
            Class<?> iface = null;
            String[] ifaceNames = {
                    "android.net.wifi.WifiManager$SoftApCallback",
                    "android.net.wifi.SoftApCallback"
            };
            Exception lastError = null;
            for (String name : ifaceNames) {
                try {
                    iface = Class.forName(name);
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
            wifiManager = context.getSystemService(Context.WIFI_SERVICE);
            if (wifiManager == null) {
                throw new IllegalStateException("WifiManager service unavailable");
            }
            for (Method m : methodsNamed(wifiManager.getClass(), "registerSoftApCallback")) {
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
            for (Method m : methodsNamed(wifiManager.getClass(), "unregisterSoftApCallback")) {
                for (Class<?> pt : m.getParameterTypes()) {
                    if (pt == callbackIface || pt.isAssignableFrom(callbackIface)) {
                        unregisterMethod = m;
                        break;
                    }
                }
                if (unregisterMethod != null) break;
            }
            InvocationHandler handler = (p, method, args) -> {
                StringBuilder sb = new StringBuilder();
                sb.append(method.getName()).append('(');
                if (args != null) {
                    for (int i = 0; i < args.length; i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(args[i] == null ? "null" : args[i].toString());
                    }
                }
                sb.append(')');
                events.add(sb.toString());
                Log.i(TAG, "SoftApCallback event: " + sb);
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            };
            proxy = Proxy.newProxyInstance(callbackIface.getClassLoader(),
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
            registerMethod.invoke(wifiManager, callArgs);
            Log.i(TAG, "registered via " + signatureOf(registerMethod) + "; collecting 10s");
            Thread.sleep(10000);
            JSONObject out = baseResult("registered");
            out.put("methodTried", signatureOf(registerMethod));
            out.put("interfaceClass", callbackIface.getName());
            JSONArray arr = new JSONArray();
            synchronized (events) {
                for (String ev : events) arr.put(ev);
            }
            out.put("events", arr);
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "softApCallbackTrial refused: " + exactError(e));
            JSONObject out = refusedResult(e);
            try {
                JSONArray arr = new JSONArray();
                synchronized (events) {
                    for (String ev : events) arr.put(ev);
                }
                out.put("events", arr);
                if (registerMethod != null) out.put("methodTried", signatureOf(registerMethod));
            } catch (JSONException ignored) {
            }
            return out.toString();
        } finally {
            try {
                if (unregisterMethod != null && wifiManager != null && proxy != null) {
                    unregisterMethod.setAccessible(true);
                    Object[] ua = new Object[unregisterMethod.getParameterCount()];
                    Class<?>[] pts = unregisterMethod.getParameterTypes();
                    for (int i = 0; i < pts.length; i++) {
                        if (pts[i].isAssignableFrom(proxy.getClass())) ua[i] = proxy;
                    }
                    unregisterMethod.invoke(wifiManager, ua);
                    Log.i(TAG, "unregistered via " + signatureOf(unregisterMethod));
                }
            } catch (Exception e) {
                Log.w(TAG, "unregisterSoftApCallback failed: " + exactError(e));
            }
            executor.shutdown();
        }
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

    @Override
    public String wifiMethodList() {
        JSONArray arr = new JSONArray();
        int wifiManagerMethodCount = 0;
        int iWifiManagerMethodCount = 0;
        String wifiManagerError = null;
        String iWifiManagerError = null;
        String binderProxyName = null;
        try {
            Class<?> wm = Class.forName("android.net.wifi.WifiManager");
            List<Method> wmAll = dedupMethods(wm.getMethods(), wm.getDeclaredMethods());
            wifiManagerMethodCount = wmAll.size();
            appendMethods(arr, "WifiManager", wmAll.toArray(new Method[0]));
        } catch (Exception e) {
            wifiManagerError = exactError(e);
            Log.w(TAG, "WifiManager enumeration failed (isolated): " + wifiManagerError);
        }
        try {
            Object binderProxy = wifiManagerBinder();
            binderProxyName = binderProxy == null ? "null" : binderProxy.getClass().getName();
            Class<?> iface = resolveIWifiManagerInterface();
            List<Method> ifaceAll = dedupMethods(iface.getMethods(), iface.getDeclaredMethods());
            iWifiManagerMethodCount = ifaceAll.size();
            appendMethods(arr, "IWifiManager", ifaceAll.toArray(new Method[0]));
        } catch (Exception e) {
            iWifiManagerError = exactError(e);
            Log.w(TAG, "IWifiManager enumeration failed (isolated): " + iWifiManagerError);
        }
        try {
            JSONObject out = baseResult("ok");
            out.put("count", arr.length());
            out.put("methods", arr);
            out.put("wifiManagerMethodCount", wifiManagerMethodCount);
            out.put("iWifiManagerMethodCount", iWifiManagerMethodCount);
            if (resolvedIWifiManagerStubClass != null) {
                out.put("iWifiManagerClass", resolvedIWifiManagerStubClass);
            }
            if (iWifiManagerError != null) out.put("iWifiManagerError", iWifiManagerError);
            if (wifiManagerError != null) out.put("wifiManagerError", wifiManagerError);
            if (binderProxyName != null) out.put("binderProxy", binderProxyName);
            Log.i(TAG, "wifiMethodList: " + arr.length() + " matching methods, scanned WifiManager="
                    + wifiManagerMethodCount + " IWifiManager=" + iWifiManagerMethodCount
                    + " (nothing invoked)");
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "wifiMethodList refused: " + exactError(e));
            return refusedResult(e).toString();
        }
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

    private static Object tryBuildWifiClient(String mac, Object macAddressObj) {
        try {
            Class<?> wifiClient = Class.forName("android.net.wifi.WifiClient");
            for (Constructor<?> ctor : wifiClient.getDeclaredConstructors()) {
                try {
                    ctor.setAccessible(true);
                    Class<?>[] pts = ctor.getParameterTypes();
                    Object[] args = new Object[pts.length];
                    boolean ok = true;
                    for (int i = 0; i < pts.length; i++) {
                        if (pts[i].getName().equals("android.net.MacAddress")) {
                            args[i] = macAddressObj;
                        } else if (pts[i] == String.class) {
                            args[i] = "";
                        } else if (pts[i] == int.class || pts[i] == Integer.class) {
                            args[i] = 0;
                        } else if (pts[i] == long.class || pts[i] == Long.class) {
                            args[i] = 0L;
                        } else if (pts[i] == boolean.class || pts[i] == Boolean.class) {
                            args[i] = false;
                        } else if (pts[i] == byte[].class) {
                            args[i] = macBytes(mac);
                        } else {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) return ctor.newInstance(args);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---- SoftApConfiguration blocked-list trials (all reflective; the public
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
        return "com.michaelobele.kurubo";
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

    @Override
    public String forceDisconnectTrial(String mac) {
        // Guard order mirrors the plugin: flag first, side-effect free while disarmed.
        if (!SpikePlugin.DEBUG_TRIALS) {
            JSONObject out = baseResult("debug_disabled");
            try {
                out.put("detail", "DEBUG_TRIALS is false in this build; controller flips it for the trial.");
                out.put("macProvided", mac != null && !mac.trim().isEmpty());
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
        try {
            String macNorm = mac == null ? "" : mac.trim().toLowerCase(Locale.ROOT);
            JSONArray attempts = new JSONArray();
            if (!macNorm.matches("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")) {
                JSONObject out = baseResult("refused");
                out.put("error", "mac_required_valid: pass an explicit colon MAC for this call, no default exists");
                out.put("attempts", attempts);
                return out.toString();
            }
            Object macAddressObj = null;
            Object wifiClientObj = null;
            Object wifiManagerObj = context == null ? null : context.getSystemService(Context.WIFI_SERVICE);
            Object wifiBinderObj = null;
            try {
                wifiBinderObj = wifiManagerBinder();
            } catch (Exception e) {
                Log.w(TAG, "IWifiManager resolution failed: " + exactError(e));
            }
            String invokedMethod = null;
            // Candidate methods: WifiManager group first, then IWifiManager group.
            List<Object[]> candidates = new ArrayList<>(); // {Method, target, where}
            try {
                Class<?> wm = Class.forName("android.net.wifi.WifiManager");
                List<Method> all = dedupMethods(wm.getMethods(), wm.getDeclaredMethods());
                for (Method m : all) {
                    if (nameMatches(m.getName())) candidates.add(new Object[]{m, wifiManagerObj, "WifiManager"});
                }
            } catch (Exception e) {
                Log.w(TAG, "WifiManager candidate enumeration failed: " + exactError(e));
            }
            try {
                Class<?> iface = resolveIWifiManagerInterface();
                List<Method> all = dedupMethods(iface.getMethods(), iface.getDeclaredMethods());
                for (Method m : all) {
                    if (nameMatches(m.getName())) candidates.add(new Object[]{m, wifiBinderObj, "IWifiManager"});
                }
            } catch (Exception e) {
                Log.w(TAG, "IWifiManager candidate enumeration failed: " + exactError(e));
            }
            for (Object[] cand : candidates) {
                Method m = (Method) cand[0];
                Object target = cand[1];
                String where = (String) cand[2];
                JSONObject attempt = new JSONObject();
                attempt.put("where", where);
                attempt.put("method", signatureOf(m));
                if (target == null) {
                    attempt.put("outcome", "skipped_no_target");
                    attempts.put(attempt);
                    continue;
                }
                if (m.getParameterCount() == 0) {
                    attempt.put("outcome", "skipped_no_parameters");
                    attempts.put(attempt);
                    continue;
                }
                // Only MAC-shaped parameters: String / MacAddress / byte[] / WifiClient-from-MacAddress.
                String badParam = null;
                for (Class<?> pt : m.getParameterTypes()) {
                    String pn = pt.getName();
                    if (!pn.equals("java.lang.String") && !pn.equals("android.net.MacAddress")
                            && !pn.equals("[B") && !pn.equals("android.net.wifi.WifiClient")) {
                        badParam = pn;
                        break;
                    }
                }
                if (badParam != null) {
                    attempt.put("outcome", "skipped_non_mac_parameter:" + badParam);
                    attempts.put(attempt);
                    continue;
                }
                try {
                    if (macAddressObj == null) macAddressObj = buildMacAddress(macNorm);
                    Object[] args = new Object[m.getParameterCount()];
                    Class<?>[] pts = m.getParameterTypes();
                    boolean buildOk = true;
                    for (int i = 0; i < pts.length; i++) {
                        String pn = pts[i].getName();
                        if (pn.equals("java.lang.String")) {
                            args[i] = macNorm;
                        } else if (pn.equals("android.net.MacAddress")) {
                            args[i] = macAddressObj;
                        } else if (pn.equals("[B")) {
                            args[i] = macBytes(macNorm);
                        } else if (pn.equals("android.net.wifi.WifiClient")) {
                            if (wifiClientObj == null) wifiClientObj = tryBuildWifiClient(macNorm, macAddressObj);
                            if (wifiClientObj == null) {
                                buildOk = false;
                                break;
                            }
                            args[i] = wifiClientObj;
                        } else {
                            buildOk = false;
                            break;
                        }
                    }
                    if (!buildOk) {
                        attempt.put("outcome", "skipped_mac_arg_build_failed");
                        attempts.put(attempt);
                        continue;
                    }
                    m.setAccessible(true);
                    Object r = m.invoke(target, args);
                    String outcome = "invoked_return=" + (r == null ? "void/null" : r.toString());
                    attempt.put("outcome", outcome);
                    attempts.put(attempt);
                    Log.i(TAG, "forceDisconnectTrial invoked " + signatureOf(m) + " -> " + outcome);
                    if (Boolean.TRUE.equals(r)) {
                        invokedMethod = signatureOf(m);
                        break;
                    }
                } catch (Exception e) {
                    attempt.put("outcome", "refused: " + exactError(e));
                    attempts.put(attempt);
                    Log.w(TAG, "forceDisconnectTrial " + signatureOf(m) + " refused: " + exactError(e));
                }
            }
            JSONObject out = baseResult(invokedMethod != null ? "invoked" : "refused");
            out.put("mac", macNorm);
            out.put("methodTried", invokedMethod == null ? "none_invoked" : invokedMethod);
            out.put("attempts", attempts);
            return out.toString();
        } catch (Exception e) {
            Log.w(TAG, "forceDisconnectTrial refused: " + exactError(e));
            JSONObject out = refusedResult(e);
            try {
                out.put("attempts", new JSONArray());
            } catch (JSONException ignored) {
            }
            return out.toString();
        }
    }
}
