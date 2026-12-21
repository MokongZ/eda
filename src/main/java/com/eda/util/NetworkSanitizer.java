package com.eda.util;

/** Clears inherited system SOCKS proxy properties so local DB connections stay direct. */
public final class NetworkSanitizer {

    private NetworkSanitizer() {}

    public static void clearSystemSocksProxyIfNeeded() {
        if ("true".equalsIgnoreCase(System.getProperty("eda.network.keep-socks-proxy"))) {
            return;
        }
        System.clearProperty("socksProxyHost");
        System.clearProperty("socksProxyPort");
    }
}
