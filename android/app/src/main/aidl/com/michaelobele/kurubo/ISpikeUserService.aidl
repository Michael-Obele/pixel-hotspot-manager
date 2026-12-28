package com.michaelobele.kurubo;

// App-defined Shizuku user-service interface (13.1.5 pattern: the service class
// extends this interface's Stub and is loaded by the Shizuku server in the
// shell-uid process). All trial methods return JSON text for the plugin to
// forward verbatim.
interface ISpikeUserService {

    void destroy() = 16777114; // Destroy method defined by Shizuku server

    String arpCat() = 1;

    String softApCallbackTrial() = 2;

    String wifiMethodList() = 3;

    String forceDisconnectTrial(String mac) = 4;

    String softApConfigSummary() = 5;

    String blockMac(String mac) = 6;

    String unblockMac(String mac) = 7;
}
