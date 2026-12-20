package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;
import cn.liuguang.cinema.catalog.IReadPublic;

interface IDirectory {
    oneway void cancel(String requestId);
    oneway void read(String sessionId, String requestId, in ParcelFileDescriptor archive, String query, in ParcelFileDescriptor result, IReadPublic network);
    // Multiple connections share the native service. Unbinding a single client
    // does not invoke Service.onUnbind until every other client has also left.
    oneway void closeSession(String sessionId);
}
