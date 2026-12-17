package cn.liuguang.cinema.catalog;
import android.os.ParcelFileDescriptor;

interface IReadPublic {
    ParcelFileDescriptor get(String address, String headers);
    ParcelFileDescriptor request(String method, String address, String headers, in byte[] body);
}
