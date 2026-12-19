package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;
import cn.liuguang.cinema.catalog.IReadPublic;

interface IDirectory {
    oneway void cancel(String requestId);
    oneway void read(String requestId, in ParcelFileDescriptor archive, String query, in ParcelFileDescriptor result, IReadPublic network);
}
