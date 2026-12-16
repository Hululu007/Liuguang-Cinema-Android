package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;
import cn.liuguang.cinema.catalog.IReadPublic;

interface IDirectory {
    oneway void read(in ParcelFileDescriptor archive, String query, in ParcelFileDescriptor result, IReadPublic network);
}
