package com.michaelobele.phm;

// Product Shizuku user-service interface (service class extends this
// interface's Stub and is loaded by the Shizuku server in the shell-uid
// process). All methods return JSON text for the plugin to forward.
interface IPhmUserService {

    void destroy() = 16777114; // Destroy method defined by Shizuku server

    String arpCat() = 1;

    String startWatch() = 2;

    String stopWatch() = 3;

    String snapshot() = 4;

    String enrich(String ip) = 5;

    String softApConfigSummary() = 6;

    String blockMac(String mac) = 7;

    String unblockMac(String mac) = 8;
}
