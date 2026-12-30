package cn.duoshelf.incomingfixture;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.json.JSONObject;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class TestFiles extends ContentProvider {
    // Both receivers reject content URIs in their own authority namespace.
    static final String AUTHORITY = "cn.duoshelfqa.incomingfixture.files";
    static final String TEXT = "跨应用收件测试\n玉兰花开 · 你好，世界！\nDuoShelf-TEXT-914\n";
    static final String PURE = "分享给双栖文件的纯文字\nDuoShelf-PLAIN-517\n";
    static final String MARKDOWN = "# 湖畔骑行手记\n"
            + "\n"
            + "周六沿着 **西岸绿道** 骑了 `18 km`，清晨的湖面还罩着一层薄雾。\n"
            + "\n"
            + "> 木桥边有观鸟台，记得带上望远镜。\n"
            + "\n"
            + "## 沿途停靠\n"
            + "\n"
            + "| 路段 | 看点 | 里程 |\n"
            + "| :--- | :--- | ---: |\n"
            + "| 北岸 | 芦苇荡 | 4 km |\n"
            + "| 西堤 | 白鹭滩 | 8 km |\n"
            + "| 南湾 | 小码头 | 6 km |\n"
            + "\n"
            + "## 出发前\n"
            + "\n"
            + "- [x] 检查胎压\n"
            + "- [x] 下载离线地图\n"
            + "- [ ] 带水和雨衣\n"
            + "\n"
            + "## 里程小记\n"
            + "\n"
            + "```kotlin\n"
            + "val route = listOf(4, 8, 6)\n"
            + "val distance = route.sum()\n"
            + "println(\"骑行 $distance km\")\n"
            + "```\n"
            + "\n"
            + "---\n"
            + "\n"
            + "下次改走 *东岸*，从 ~~北门~~ 南门进。\n";
    static final String HTML = "<!doctype html>\n"
            + "<html lang=\"zh\">\n"
            + "<head>\n"
            + "  <meta charset=\"utf-8\">\n"
            + "  <title>春天的手记</title>\n"
            + "  <style>\n"
            + "    body { margin: 0; color: #233d36; font: 16px/1.7 sans-serif; }\n"
            + "    main { max-width: 760px; margin: auto; padding: 6%; }\n"
            + "    small { color: #397367; font-size: 13px; letter-spacing: 2px }\n"
            + "    h1 { margin: 8px 0 16px; font-size: 32px }\n"
            + "    svg { display: block; width: 100%; border-radius: 14px; }\n"
            + "    h2 { font-size: 20px; margin: 20px 0 0 }\n"
            + "    p { margin: 6px 0 12px }\n"
            + "    footer { border-top: 1px solid #dfeae7; padding-top: 12px; color: #486963; font-size: 13px }\n"
            + "  </style>\n"
            + "</head>\n"
            + "<body>\n"
            + "  <main>\n"
            + "    <small>自然笔记　 /　 Vol. 01</small>\n"
            + "    <h1>湖畔的清晨</h1>\n"
            + "    <svg viewBox=\"0 0 600 272\" xmlns=\"http://www.w3.org/2000/svg\">\n"
            + "      <rect width=\"600\" height=\"272\" fill=\"#ffebce\"/>\n"
            + "      <circle cx=\"424\" cy=\"93\" r=\"44\" fill=\"#f3a268\"/>\n"
            + "      <path d=\"M0 113Q90 26 180 104T350 104Q401 60 510 126L600 102V184H0\" fill=\"#afc7b6\"/>\n"
            + "      <path d=\"M0 94Q58 95 125 142T330 139Q392 130 600 68V191H0\" fill=\"#528778\"/>\n"
            + "      <path d=\"M0 108L178 184H0M600 124L349 180H600\" fill=\"#25584e\"/>\n"
            + "      <rect y=\"175\" width=\"600\" height=\"97\" fill=\"#88b8aa\"/>\n"
            + "      <path d=\"M391 186h75m-91 15h64m-48 21h82M56 202h114m-63 29h122M302 246h84\" stroke=\"#fff4e0\" stroke-width=\"4\" stroke-linecap=\"round\"/>\n"
            + "    </svg>\n"
            + "    <h2>沿着水面看远山</h2>\n"
            + "    <p>穿过一片低矮的芦苇，湖面突然开阔起来。两只白鹭飞过小岛，水面留下一道细长的波纹。</p>\n"
            + "    <footer>湖岸观察日记　·　DuoShelf-HTML-914</footer>\n"
            + "  </main>\n"
            + "  <script>document.body.innerText = 'SCRIPTS-ENABLED'</script>\n"
            + "</body>\n"
            + "</html>\n";
    static final int SLOW_BLOCKS = 1024;
    static final int CHUNK = 8192;

    static final class Sample {
        final String key, name, mime;
        final File file, replacement;
        final boolean slow, metadataOnly, once;
        final Long advertised;
        final long size;
        Sample(Context ctx, String key, String name, String content) {
            this.key = key;
            this.name = name;
            slow = key.equals("slow");
            metadataOnly = key.equals("cancel-query");
            once = key.startsWith("once-");
            String dataKey = once ? key.substring(5) : key;
            switch (dataKey) {
                case "png": case "no-name": mime = "image/png"; break;
                case "md": mime = "text/markdown"; break;
                case "html": mime = "text/html"; break;
                case "xhtml": mime = "application/xhtml+xml"; break;
                case "pdf": mime = "application/pdf"; break;
                case "epub": mime = "application/epub+zip"; break;
                case "docx": mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"; break;
                case "bin": case "code": case "binary": case "zero": mime = "application/octet-stream"; break;
                default: mime = "text/plain";
            }
            // Keys are internal constants from sample(), never DISPLAY_NAME or a path from another app.
            file = new File(ctx.getFilesDir(), "sample-" + dataKey);
            replacement = key.equals("changing") ? new File(ctx.getFilesDir(), "sample-changed") : null;
            if (replacement != null && !replacement.exists()) {
                try (FileOutputStream out = new FileOutputStream(replacement)) {
                    out.write(changingBytes(true));
                } catch (IOException e) { throw new IllegalStateException(e); }
            }
            if (!metadataOnly && !slow && !file.exists()) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    switch (dataKey) {
                        case "changing": out.write(changingBytes(false)); break;
                        case "png": case "no-name": writePng(out); break;
                        case "pdf": PdfSample.write(out); break;
                        case "epub": BookSamples.epub(out); break;
                        case "docx": BookSamples.docx(out); break;
                        case "binary": {
                            byte[] bytes = new byte[128 * 1024 + 1];
                            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)(i * 37 + (i >>> 8));
                            out.write(bytes);
                            break;
                        }
                        case "zero": break;
                        default: out.write(content.getBytes(StandardCharsets.UTF_8));
                    }
                } catch (IOException e) { throw new IllegalStateException(e); }
            }
            size = metadataOnly ? 17L : slow ? SLOW_BLOCKS * CHUNK : file.length();
            switch (key) {
                case "unknown": advertised = null; break;
                case "short": advertised = 4096L; break;
                case "long": advertised = 3L; break;
                case "zero-long": advertised = 0L; break;
                default: advertised = size;
            }
        }
        Uri uri(String id) { return Uri.parse("content://" + AUTHORITY).buildUpon().appendPath(id).appendPath(key).build(); }
        private static String hash(File input) {
            try {
                byte[] content = java.nio.file.Files.readAllBytes(input.toPath());
                StringBuilder sb = new StringBuilder();
                for (byte b : MessageDigest.getInstance("SHA-256").digest(content))
                    sb.append(String.format(Locale.ROOT, "%02x", b & 255));
                return sb.toString();
            } catch (Exception e) { throw new IllegalStateException(e); }
        }
        JSONObject expected() {
            if (replacement != null && replacement.length() != size) throw new IllegalStateException("Changed length");
            return Audit.object("key", key, "name", name, "mime", mime, "bytes", size,
                    "declaredBytes", advertised, "sha256", slow || metadataOnly ? null : hash(file),
                    "singleUse", once, "reopenedSha256", replacement == null ? null : hash(replacement));
        }
    }

    private static byte[] changingBytes(boolean changed) {
        byte[] bytes = new byte[300 * 1024];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)(i % 80 == 79 ? '\n' : 'a' + i % 26);
        byte[] title = (changed ? "DuoShelf-CHANGE-B-926\n\n" : "DuoShelf-CHANGE-A-314\n\n").getBytes(StandardCharsets.US_ASCII);
        byte[] tail = "\nDuoShelf-TAIL-307200\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(title, 0, bytes, 0, title.length);
        System.arraycopy(tail, 0, bytes, bytes.length - tail.length, tail.length);
        return bytes;
    }

    // One deterministic four-color test card. Compression is performed by the test device.
    private static void writePng(OutputStream out) throws IOException {
        Bitmap image = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(image);
            Paint paint = new Paint();
            int[] colors = { 0xff1a7d74, 0xffffb649, 0xff384883, 0xffd85674 };
            for (int i = 0; i < 4; i++) {
                int x = i % 2 * 240, y = i / 2 * 160;
                paint.setColor(colors[i]);
                canvas.drawRect(x, y, x + 240, y + 160, paint);
            }
            paint.setColor(0xffffffff);
            canvas.drawCircle(240, 160, 51, paint);
            paint.setColor(0xff183c45);
            canvas.drawCircle(240, 160, 33, paint);
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("fixture PNG");
        } finally { image.recycle(); }
    }

    static synchronized Sample sample(Context ctx, String key) {
        switch (key) {
            case "once-md": return new Sample(ctx, "once-md", "湖畔骑行.md", MARKDOWN);
            case "once-html": return new Sample(ctx, "once-html", "春天的手记.html", HTML);
            case "xhtml": return new Sample(ctx, "xhtml", null, HTML);
            case "once-text": return new Sample(ctx, "once-text", "单次来信.txt", TEXT);
            case "once-png": return new Sample(ctx, "once-png", "单次图样.png", "");
            case "once-pdf": return new Sample(ctx, "once-pdf", "单次翻页.pdf", "");
            case "changing": return new Sample(ctx, "changing", "变化文本.txt", "");
            case "text": return new Sample(ctx, "text", "随手记 · 玉兰.txt", TEXT);
            case "png": return new Sample(ctx, "png", "四色图样.png", "");
            case "no-name": return new Sample(ctx, "no-name", null, "");
            case "cancel-query": return new Sample(ctx, "cancel-query", "取消查询.txt", "");
            case "pdf": return new Sample(ctx, "pdf", "双色翻页.pdf", "");
            case "epub": return new Sample(ctx, "epub", "玉兰小集.epub", "");
            case "docx": return new Sample(ctx, "docx", "玉兰观察记录.docx", "");
            case "code": return new Sample(ctx, "code", "玉兰示例.kt",
                    "package demo\n\n// 跨应用 Kotlin 预览\nfun main() {\n    val flowers = 3\n"
                    + "    println(\"DuoShelf-CODE-161\")\n    println(flowers)\n}\n");
            case "binary": return new Sample(ctx, "binary", "采样序列.bin", "");
            case "zero": return new Sample(ctx, "zero", "确实为空.bin", "");
            case "batchtext": return new Sample(ctx, "batchtext", "随附说明.txt", "批量文件交接\nDuoShelf-BATCH-307\n");
            case "one": return new Sample(ctx, "one", "重名记录.txt", "第一份\nDuoShelf-ONE-261\n");
            case "two": return new Sample(ctx, "two", "重名记录.txt", "第二份\nDuoShelf-TWO-752\n");
            case "cancel": return new Sample(ctx, "cancel", "放弃接收.txt", "不应保存\nDuoShelf-CANCEL-129\n");
            case "slow": return new Sample(ctx, "slow", "取消传输.txt", "");
            case "bad": return new Sample(ctx, "bad", "../越界测试.txt", "DuoShelf-BAD-339\n");
            case "backslash": return new Sample(ctx, "backslash", "..\\越界测试.txt", "DuoShelf-BAD-340\n");
            case "unknown": return new Sample(ctx, "unknown", "大小未知.txt", TEXT);
            case "short": return new Sample(ctx, "short", "比声明短.txt", "abc");
            case "long": return new Sample(ctx, "long", "比声明长.txt", "DuoShelf-LONG-834\n");
            case "zero-long": return new Sample(ctx, "zero-long", "标称空文件.txt", "DuoShelf-ZERO-LONG-335\n");
            case "bin": return new Sample(ctx, "bin", "通用类型 · 玉兰.txt", TEXT);
            default: throw new IllegalArgumentException("Unrecognized fixture key");
        }
    }

    private Sample resolve(Uri uri, String event) {
        List<String> parts = uri.getPathSegments();
        if (!AUTHORITY.equals(uri.getAuthority()) || parts.size() != 2 || !parts.get(0).matches("[a-f0-9]{32}"))
            throw new IllegalArgumentException("Malformed fixture URI");
        Sample file = sample(getContext(), parts.get(1));
        Audit.event(getContext(), parts.get(0), event, file.key, Binder.getCallingUid());
        return file;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return resolve(uri, "type").mime; }
    @Override public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order) {
        return query(uri, projection, sel, args, order, null);
    }

    @Override public Cursor query(Uri uri, String[] projection, Bundle queryArgs, CancellationSignal signal) {
        return query(uri, projection, null, null, null, signal);
    }

    @Override public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order,
                                  CancellationSignal signal) {
        Sample item = resolve(uri, "query");
        if (item.metadataOnly) {
            String id = uri.getPathSegments().get(0);
            int caller = Binder.getCallingUid();
            CountDownLatch cancelled = new CountDownLatch(1);
            if (signal != null) signal.setOnCancelListener(cancelled::countDown);
            Audit.event(getContext(), id, "query-start", item.key, caller);
            try {
                boolean stopped = cancelled.await(15, TimeUnit.SECONDS);
                Audit.event(getContext(), id, stopped ? "query-cancelled" : "query-timeout", item.key, caller);
                throw new OperationCanceledException(stopped ? "Cancelled by receiver" : "Timed out waiting for cancellation");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                Audit.event(getContext(), id, "query-interrupted", item.key, caller);
                throw new OperationCanceledException("Fixture query interrupted");
            } finally {
                if (signal != null) signal.setOnCancelListener(null);
            }
        }
        String[] cols = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add(item.name);
            else if (OpenableColumns.SIZE.equals(column)) row.add(item.advertised);
            else if ("mime_type".equals(column)) row.add(item.mime);
            else row.add(null);
        }
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only fixture");
        Sample item = resolve(uri, "open");
        if (item.metadataOnly) throw new FileNotFoundException("Metadata only");
        final String id = uri.getPathSegments().get(0);
        final int caller = Binder.getCallingUid();
        final Context ctx = getContext();
        if (item.once || item.replacement != null) {
            // Atomic also across simultaneous binder calls and restarts of the provider.
            // resolve() validated the 32 hexadecimal characters before this private path is built.
            final boolean first;
            try { first = new File(ctx.getFilesDir(), "opened-" + id).createNewFile(); }
            catch (IOException e) { throw new FileNotFoundException("Cannot track run"); }
            if (!first && item.once) {
                Audit.event(ctx, id, "open-denied", item.key, caller);
                throw new FileNotFoundException("Single-use fixture was already opened");
            }
            File source = first ? item.file : item.replacement;
            ParcelFileDescriptor result = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
            Audit.event(ctx, id, first ? "open-first" : "open-changed", item.key, caller);
            return result;
        }
        if (!item.slow) return ParcelFileDescriptor.open(item.file, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            final ParcelFileDescriptor[] ends = ParcelFileDescriptor.createReliablePipe();
            new Thread(() -> {
                byte[] chunk = new byte[CHUNK];
                java.util.Arrays.fill(chunk, (byte)'X');
                String status = "pipe-complete";
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(ends[1])) {
                    for (int i = 0; i < SLOW_BLOCKS; i++) {
                        out.write(chunk);
                        if (i == 0) Audit.event(ctx, id, "pipe-start", "slow", caller);
                        android.os.SystemClock.sleep(30);
                    }
                } catch (IOException closed) { status = "pipe-closed"; }
                Audit.event(ctx, id, status, "slow", caller);
            }, "Synthetic-8MiB-pipe").start();
            return ends[0];
        } catch (IOException e) { throw new FileNotFoundException(e.toString()); }
    }

    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] args) { throw new UnsupportedOperationException(); }
}
