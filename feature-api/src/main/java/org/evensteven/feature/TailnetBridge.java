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
    long ensureSipRelay(String host, long port, String transport);
    void rebindRelays();
    void stop();
    void logout();
}
