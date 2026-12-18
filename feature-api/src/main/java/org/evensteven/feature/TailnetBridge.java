package org.evensteven.feature;

/** Optional embedded networking. No dependency on the Android or Go runtime. */
public interface TailnetBridge {
    interface Listener {
        void onStateChanged(String state, String ip, String loginUrl, String detail);
        void onLog(String line);
    }

    void start(String stateDirectory, String hostname, String authKey, String controlUrl,
               Listener listener);
    void updateInterfaces(String json);
    /**
     * Opens/reuses a loopback SIP relay. For TLS transport the bridge
     * terminates TLS at the loopback leg and re-encrypts to the remote
     * with verified TLS (#377); caCertPath is an optional PEM CA bundle
     * for that verification (empty = system roots, never insecure).
     */
    long ensureSipRelay(String host, long port, String transport, String caCertPath);
    void rebindRelays();
    void stop();
    void logout();
}
