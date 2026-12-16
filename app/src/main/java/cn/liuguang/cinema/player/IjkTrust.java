package cn.liuguang.cinema.player;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** Native FFmpeg uses OpenSSL, which does not read Android's trust configuration.
 * Export only the platform's accepted public roots. Never accept a CA from a site. */
final class IjkTrust {
    private static long lastWrite = -1;
    private IjkTrust() {}

    static synchronized String bundle(Context context) throws GeneralSecurityException, IOException {
        File file = new File(context.getNoBackupFilesDir(),"ijk-system-roots.pem");
        long now = SystemClock.elapsedRealtime();
        if (lastWrite >= 0 && now-lastWrite < 300_000 && file.length()>0) return file.getPath();
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init((KeyStore) null);
        StringBuilder pem = new StringBuilder();
        for (TrustManager manager : managers.getTrustManagers()) {
            if (!(manager instanceof X509TrustManager)) continue;
            for (X509Certificate root : ((X509TrustManager) manager).getAcceptedIssuers()) {
                pem.append("-----BEGIN CERTIFICATE-----\n");
                String text = Base64.encodeToString(root.getEncoded(),Base64.NO_WRAP);
                for (int i=0; i<text.length(); i+=64)
                    pem.append(text,i,Math.min(i+64,text.length())).append('\n');
                pem.append("-----END CERTIFICATE-----\n");
            }
        }
        if (pem.length()==0) throw new GeneralSecurityException("No trusted roots");
        AtomicFile out = new AtomicFile(file);
        FileOutputStream stream = out.startWrite();
        try {
            stream.write(pem.toString().getBytes(StandardCharsets.US_ASCII));
            out.finishWrite(stream);
        } catch (IOException | RuntimeException error) {
            out.failWrite(stream);
            throw error;
        }
        lastWrite = now;
        return file.getPath();
    }
}
