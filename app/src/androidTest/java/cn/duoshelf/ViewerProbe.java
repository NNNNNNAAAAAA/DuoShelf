package cn.duoshelf;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.ResultReceiver;
import android.provider.OpenableColumns;
import android.system.Os;
import java.nio.ByteBuffer;

/** A real second UID without storage or network permissions. Packaged ONLY in the test APK. */
public final class ViewerProbe extends Activity {
    private static void verify(boolean ok, String step) {
        if (!ok) throw new IllegalStateException(step);
    }

    private boolean started;

    // Model an actual foreground reader. Finishing inside the first resume transaction
    // can race the window transition before the launching activity has even paused.
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || started || isFinishing()) return;
        started = true;
        getWindow().getDecorView().postOnAnimation(this::readGrant);
    }

    private void readGrant() {
        Intent request = getIntent();
        @SuppressWarnings("deprecation")
        ResultReceiver receiver = android.os.Build.VERSION.SDK_INT >= 33
                ? request.getParcelableExtra("reply", ResultReceiver.class) : request.getParcelableExtra("reply");
        if (receiver == null || request.getData() == null ||
                !"cn.duoshelf.qa.open".equals(request.getData().getAuthority())) {
            finish();
            return;
        }
        new Thread(() -> {
            Bundle result = new Bundle();
            try {
                inspect(request);
                result.putInt("uid", Process.myUid());
            } catch (Throwable problem) {
                result.putString("failure", problem.getClass().getSimpleName() + " " + problem.getMessage());
            }
            runOnUiThread(() -> {
                finish();
                receiver.send(0, result);
            });
        }, "ViewerProbe").start();
    }

    private void inspect(Intent request) throws Exception {
        ContentResolver resolver = getContentResolver();
        Uri file = request.getData();
        Uri other = Uri.parse(request.getStringExtra("other"));
        String type = request.getType();
        verify(Intent.ACTION_VIEW.equals(request.getAction()) && type.equals(resolver.getType(file)), "type");
        verify(checkUriPermission(file, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_GRANTED, "missing read grant");
        verify(checkUriPermission(file, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                == PackageManager.PERMISSION_DENIED, "unexpected write grant");
        verify(checkUriPermission(other, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_DENIED, "sibling readable");
        long length;
        String[] columns = {OpenableColumns.SIZE, "mime_type", OpenableColumns.DISPLAY_NAME, "_data"};
        try (Cursor cursor = resolver.query(file, columns, null, null, null)) {
            verify(cursor != null && cursor.moveToFirst(), "query");
            length = cursor.getLong(0);
            verify(length > 80 && type.equals(cursor.getString(1)), "metadata");
            verify(file.getLastPathSegment().equals(cursor.getString(2)) && cursor.isNull(3), "name / private path");
        }
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(file, "r")) {
            verify(pfd != null && pfd.getStatSize() == length, "remote stat");
            byte[] data = new byte[24];
            verify(Os.pread(pfd.getFileDescriptor(), data, 0, 24, length - 24) == 24, "seek to end");
            verify(Os.pread(pfd.getFileDescriptor(), data, 0, 24, 0) == 24, "seek to start");
            if ("application/pdf".equals(type)) {
                try (PdfRenderer pdf = new PdfRenderer(ParcelFileDescriptor.dup(pfd.getFileDescriptor()))) {
                    verify(pdf.getPageCount() == 1, "read PDF");
                    try (PdfRenderer.Page page = pdf.openPage(0)) {
                        verify(page.getWidth() == 210 && page.getHeight() == 297, "PDF page size");
                        Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
                        try {
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            int pixel = bitmap.getPixel(32, 32);
                            verify(Color.alpha(pixel) == 255 && Color.red(pixel) < 10
                                    && Color.green(pixel) > 245 && Color.blue(pixel) > 245, "PDF page content");
                        } finally { bitmap.recycle(); }
                    }
                }
            } else {
                MediaExtractor media = new MediaExtractor();
                try {
                    media.setDataSource(pfd.getFileDescriptor(), 0, length);
                    verify(media.getTrackCount() == 1, "track");
                    MediaFormat format = media.getTrackFormat(0);
                    verify(format.getString(MediaFormat.KEY_MIME).startsWith(type.split("/")[0] + "/"), "media kind");
                    verify(format.getLong(MediaFormat.KEY_DURATION) >= 1_000_000L, "media duration");
                    media.selectTrack(0);
                    media.seekTo(1_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    verify(media.getSampleTime() > 0, "nonzero seek");
                    verify(media.readSampleData(ByteBuffer.allocate(65536), 0) > 0, "read after seek");
                } finally { media.release(); }
            }
        }
    }
}
