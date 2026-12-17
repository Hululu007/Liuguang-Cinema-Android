package cn.liuguang.cinema;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.TextView;
import android.provider.MediaStore;
import java.io.DataInputStream;
import java.io.InputStream;

/** Runs in the test APK's UID. Accept only the generated chart in a disposable emulator. */
public final class QaExternalViewer extends Activity {
    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        var label = new TextView(this);
        label.setText("QA FAIL");
        setContentView(label);
        Intent i = getIntent();
        Uri u = i.getData();
        int forbidden = Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
        if (!Build.FINGERPRINT.contains("sdk") || u == null || !"media".equals(u.getAuthority()) ||
                !"content".equals(u.getScheme()) || !Intent.ACTION_VIEW.equals(i.getAction()) ||
                !"video/*".equals(i.getType()) || (i.getFlags() & forbidden) != 0 ||
                (i.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 ||
                i.getClipData() == null || i.getClipData().getItemCount() != 1 ||
                !u.equals(i.getClipData().getItemAt(0).getUri()) || i.getIntExtra("position",0) <= 0 ||
                i.getExtras() == null || i.getExtras().size() != 1) return;
        try (var cursor = getContentResolver().query(u, new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                null,null,null)) {
            if (cursor == null || !cursor.moveToFirst() || !cursor.getString(0).matches("lg-qa-[a-f0-9-]+[.]mp4")) return;
            try (InputStream input = getContentResolver().openInputStream(u)) {
                if (input == null) return;
                var stream = new DataInputStream(input);
                if (stream.readInt() >= 8 && stream.readInt() == 0x66747970) label.setText("QA PASS");
            }
        } catch (Exception unreadable) {
            label.setText("QA READ FAILED");
        }
    }
}
