package cn.duoshelf.incomingfixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.UUID;

/** An independent UID. Only predeclared synthetic cases can be sent, and only to the two DuoShelf packages. */
public final class SendActivity extends Activity {
    static final String RECEIVER = "cn.duoshelf.IncomingActivity";
    static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final String[] MIMES = {
        "text/plain", "text/markdown", "text/html", "application/xhtml+xml", "application/json", "application/xml",
        "image/png", "image/jpeg", "image/webp", "image/*", "application/pdf", "application/epub+zip",
        "application/x-mobipocket-ebook", "application/vnd.amazon.mobi8-ebook", "application/msword",
        "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/zip", "application/x-7z-compressed", "application/octet-stream",
        "audio/mpeg", "video/mp4", "*/*"
    };

    private String target, id;
    private boolean departed;
    private final ArrayList<Uri> direct = new ArrayList<>();
    private TextView status;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        status = new TextView(this);
        status.setTextSize(20);
        status.setPadding(35, 80, 35, 35);
        setContentView(status);
        if (state != null) {
            status.setText("DuoShelf sender QA\nRestored. No re-send.");
            return;
        }
        id = UUID.randomUUID().toString().replace("-", "");
        target = option("target", "cn.duoshelf.qa");
        String test = option("test", "resolver");
        String route = option("route", "explicit");
        JSONObject log = Audit.object("id", id, "test", test, "route", route,
                "target", target, "senderUid", Process.myUid());
        String result;
        try {
            if (!target.equals("cn.duoshelf.qa") && !target.equals("cn.duoshelf"))
                throw new IllegalArgumentException("Only DuoShelf and its QA package");
            if (!route.equals("implicit") && !route.equals("explicit")) throw new IllegalArgumentException("route");
            Audit.event(this, id, "sender-start", test, Process.myUid());
            int targetUid = getPackageManager().getApplicationInfo(target, 0).uid;
            if (targetUid == Process.myUid()) throw new IllegalStateException("UIDs must differ");
            log.put("targetUid", targetUid);
            if (test.equals("resolver")) {
                log.put("resolver", resolver());
                result = "queried";
            } else {
                Intent intent = prepare(test, log).setPackage(target);
                boolean matches = match(intent);
                log.put("matches", matches);
                log.put("action", intent.getAction());
                log.put("mime", intent.getType());
                log.put("clipCount", intent.getClipData() == null ? 0 : intent.getClipData().getItemCount());
                log.put("extraStream", intent.hasExtra(Intent.EXTRA_STREAM));
                log.put("readFlag", (intent.getFlags() & READ) != 0);
                log.put("directGrants", direct.size());
                if (route.equals("explicit")) intent.setComponent(new ComponentName(target, RECEIVER));
                if (route.equals("implicit") && !matches) result = "unresolved";
                else {
                    startActivity(intent);
                    result = "sent";
                }
            }
        } catch (Exception e) {
            result = "blocked";
            try { log.put("error", e.toString()); } catch (Exception ignored) {}
        }
        if (!"sent".equals(result)) revoke();
        try { log.put("status", result); } catch (Exception ignored) {}
        Audit.result(this, log);
        status.setText("DuoShelf sender QA\n" + test + " · " + result + "\n" + target + "\n" + id);
    }

    private String option(String name, String fallback) {
        String value = getIntent().getStringExtra(name);
        return value == null ? fallback : value;
    }

    private boolean match(Intent intent) {
        for (ResolveInfo resolved : getPackageManager().queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (resolved.activityInfo != null && target.equals(resolved.activityInfo.packageName)
                    && RECEIVER.equals(resolved.activityInfo.name) && resolved.activityInfo.exported) return true;
        }
        return false;
    }

    private JSONArray resolver() {
        JSONArray rows = new JSONArray();
        Uri file = TestFiles.sample(this, "text").uri(id);
        for (String action : new String[]{Intent.ACTION_VIEW, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE}) {
            for (String type : MIMES) {
                Intent request = new Intent(action).setPackage(target);
                if (Intent.ACTION_VIEW.equals(action)) request.setDataAndType(file, type);
                else request.setType(type);
                rows.put(Audit.object("action", action, "type", type, "matches", match(request)));
            }
        }
        rows.put(Audit.object("action", Intent.ACTION_VIEW, "type", "https",
                "matches", match(new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/synthetic")).setPackage(target))));
        return rows;
    }

    private Intent prepare(String test, JSONObject log) throws Exception {
        JSONArray expected = new JSONArray();
        log.put("files", expected);
        if (test.equals("plain-text") || test.equals("plain-clip")) {
            log.put("text", TestFiles.PURE);
            Intent request = new Intent(Intent.ACTION_SEND).setType("text/plain");
            if (test.equals("plain-text")) request.putExtra(Intent.EXTRA_TEXT, TestFiles.PURE);
            else request.setClipData(ClipData.newPlainText("fixture", TestFiles.PURE));
            return request;
        }
        if (test.equals("bad-scheme")) {
            Uri unsupported = Uri.parse("android.resource://cn.duoshelf.incomingfixture/0");
            Intent request = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, unsupported);
            request.setClipData(ClipData.newRawUri("invalid", unsupported));
            return request;
        }
        if (test.equals("empty")) return new Intent(Intent.ACTION_SEND).setType("text/plain");

        String[] keys;
        switch (test) {
            case "send-text": case "send-extra": case "send-clip": case "send-both":
            case "view-text": case "denied": case "denied-view":
                keys = new String[]{"text"}; break;
            case "send-png": case "view-png": keys = new String[]{"png"}; break;
            case "view-once-md": case "view-once-html": case "view-xhtml":
            case "view-once-pdf": case "view-once-text": case "view-once-png": case "view-changing":
            case "view-bin": case "view-code": case "view-pdf": case "view-epub": case "view-docx": case "view-no-name":
                keys = new String[]{test.substring(5)}; break;
            case "multiple-empty": keys = new String[]{"binary", "zero", "batchtext"}; break;
            case "short": case "long": case "zero-long": keys = new String[]{test}; break;
            case "multiple": case "multiple-clip": case "multiple-extra":
                keys = new String[]{"text", "png"}; break;
            case "duplicate-names": keys = new String[]{"one", "two"}; break;
            case "duplicate-uri": keys = new String[]{"text", "text"}; break;
            case "cancel": case "cancel-query": keys = new String[]{test}; break;
            case "slow": keys = new String[]{"slow"}; break;
            case "unknown-size": keys = new String[]{"unknown"}; break;
            case "bad-name": keys = new String[]{"bad"}; break;
            case "bad-backslash": keys = new String[]{"backslash"}; break;
            case "bad-mixed": keys = new String[]{"text", "bad"}; break;
            default: throw new IllegalArgumentException("Unknown test");
        }
        ArrayList<Uri> streams = new ArrayList<>();
        String mime = null;
        for (String key : keys) {
            TestFiles.Sample file = TestFiles.sample(this, key);
            Uri uri = file.uri(id);
            if (!streams.contains(uri)) expected.put(file.expected());
            streams.add(uri);
            if (mime == null) mime = file.mime;
            else if (!mime.equals(file.mime)) mime = "*/*";
        }
        boolean view = test.startsWith("view-") || test.equals("denied-view");
        boolean multi = keys.length > 1;
        boolean denied = test.equals("denied") || test.equals("denied-view");
        Intent request = new Intent(view ? Intent.ACTION_VIEW : multi ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
        request.setType(mime);
        if (view) request.setDataAndType(streams.get(0), mime);
        else if (!test.endsWith("-clip")) {
            if (multi) request.putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams);
            else request.putExtra(Intent.EXTRA_STREAM, streams.get(0));
        }
        if (test.endsWith("-extra")) {
            // Prevent Android from auto-migrating EXTRA_STREAM to ClipData. No URI in the placeholder.
            request.setClipData(ClipData.newPlainText("fixture", ""));
            for (Uri uri : streams) {
                grantUriPermission(target, uri, READ);
                direct.add(uri);
            }
        } else if (!view && !test.equals("send-text") && !test.equals("send-png")) {
            // A supplied ClipData also prevents auto-migration granting READ in the denial test.
            ClipData clip = ClipData.newRawUri("fixture", streams.get(0));
            for (int i = 1; i < streams.size(); i++) clip.addItem(new ClipData.Item(streams.get(i)));
            request.setClipData(clip);
        }
        if (!denied && direct.isEmpty()) request.addFlags(READ);
        return request;
    }

    private void revoke() {
        for (Uri uri : direct) revokeUriPermission(target, uri, READ);
        direct.clear();
    }
    @Override protected void onPause() { departed = true; super.onPause(); }
    @Override protected void onResume() {
        super.onResume();
        if (departed && id != null) {
            revoke();
            Audit.event(this, id, "sender-resumed", "-", Process.myUid());
            departed = false;
        }
    }
    @Override public void onDestroy() { revoke(); super.onDestroy(); }
}
