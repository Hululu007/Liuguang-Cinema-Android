package cn.liuguang.cinema.player;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import java.io.IOException;
import java.io.InterruptedIOException;
import tv.danmaku.ijk.media.player.misc.IMediaDataSource;

/** IJK random access backed by the same range-aware transport as EXO. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class IjkInput extends android.media.MediaDataSource implements IMediaDataSource {
    private final DataSource.Factory factory;
    private final Uri uri;
    private DataSource source;
    private long cursor;
    private long total = C.LENGTH_UNSET;
    private volatile boolean cancelled;
    private volatile IOException lastFailure;
    IOException lastFailure() { return lastFailure; }
    IjkInput(DataSource.Factory factory, Uri uri) {
        this.factory = factory;
        this.uri = uri;
    }
    private void seek(long at) throws IOException {
        if (cancelled) throw new InterruptedIOException();
        if (source != null && cursor == at) return;
        drop();
        source = factory.createDataSource();
        try {
            long count = source.open(new DataSpec.Builder().setUri(uri).setPosition(at).build());
            if (count >= 0) total = at + count;
            cursor = at;
            lastFailure = null;
        } catch (IOException error) {
            lastFailure = error;
            drop();
            throw error;
        }
    }
    @Override public synchronized long getSize() throws IOException {
        if (source == null && total < 0) seek(0);
        return total;
    }
    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (position < 0 || total >= 0 && position >= total) return -1;
        for (int step = 0; step < 3; step++) {
            try {
                seek(position);
                int count = source.read(buffer, offset, length);
                if (count > 0) cursor += count;
                return count;
            } catch (IOException error) {
                lastFailure = error;
                drop();
                if (cancelled || step == 2 || !retryable(error)) throw error;
                try { Thread.sleep(220L << step); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); throw new InterruptedIOException(); }
            }
        }
        throw new IOException("Read interrupted");
    }
    private static boolean retryable(IOException error) {
        for (Throwable e = error; e != null; e = e.getCause()) {
            if (e instanceof javax.net.ssl.SSLException || e instanceof SecurityException) return false;
            if (e instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException http) {
                int code = http.responseCode;
                return code == 408 || code == 429 || code == 500 || code == 502 || code == 503 || code == 504;
            }
        }
        return !(error instanceof InterruptedIOException) || error instanceof java.net.SocketTimeoutException;
    }
    void cancel() { cancelled = true; }
    private void drop() throws IOException {
        DataSource old = source;
        source = null;
        if (old != null) old.close();
    }
    @Override public synchronized void close() throws IOException { cancelled = true; drop(); }
}
