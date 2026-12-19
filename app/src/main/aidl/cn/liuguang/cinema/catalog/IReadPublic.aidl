package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;

interface IReadPublic {
    // "-" delegates to the site's own preferences. Never returns a host cookie.
    String cookie(String key, boolean write, String value);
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
