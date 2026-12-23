package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;

interface IReadPublic {
    // "-" delegates to the site's own preferences. LINKED returns only an
    // opaque reference. Only an explicit, current SHARED grant may return a
    // provider cookie or short-lived access token, never a refresh token.
    String cookie(String key, boolean write, String value);
    // The host selects a verified component scope. Only the first load needs
    // a snapshot. A gesture may stage one typed delta before its reply.
    String readSettings();
    // Encrypted repository-scoped storage for native-scanned credentials.
    String readNativeCredentials();
    boolean stageNativeCredentials(String changes);
    // Synchronous edges only on a new archive. Never retry an interrupted
    // native bootstrap as if the old reader had simply been disconnected.
    void initializing(boolean active);
    boolean stageSettings(String changes);
    boolean showWindow(String ticket);
    oneway void windowState(String ticket, boolean visible);
    void cancelWindow(String ticket);
    // Only the active local dialog can prepare a verified client handoff.
    boolean prepareClient(String ticket, int provider);
    oneway void leaveClient(String ticket);
    ParcelFileDescriptor get(String address, String headers);
    // Optional single bounded writer for an already authorized local live request.
    ParcelFileDescriptor openLive();
    ParcelFileDescriptor request(String method, String address, String headers, in byte[] body);
}
