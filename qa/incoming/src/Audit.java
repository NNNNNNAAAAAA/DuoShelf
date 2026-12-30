package cn.duoshelf.incomingfixture;

import android.content.Context;
import android.os.Process;
import android.util.Log;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class Audit {
    private static final String TAG = "IncomingFixture";
    static JSONObject object(Object... fields) {
        try {
            JSONObject value = new JSONObject();
            for (int i = 0; i < fields.length; i += 2)
                value.put((String) fields[i], fields[i + 1] == null ? JSONObject.NULL : fields[i + 1]);
            return value;
        } catch (JSONException bad) { throw new IllegalStateException(bad); }
    }

    private static synchronized void write(Context ctx, String file, JSONObject item, boolean append) {
        try (FileOutputStream stream = new FileOutputStream(new File(ctx.getFilesDir(), file), append)) {
            stream.write((item.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException error) { throw new IllegalStateException(error); }
    }

    static void event(Context ctx, String id, String kind, String key, int caller) {
        JSONObject data = object("id", id, "event", kind, "key", key, "callerUid", caller, "senderUid", Process.myUid(),
                "elapsedMs", android.os.SystemClock.elapsedRealtime());
        write(ctx, "audit.jsonl", data, true);
        Log.i(TAG, data.toString());
    }

    static void result(Context ctx, JSONObject data) {
        write(ctx, "result.json", data, false);
        Log.i(TAG, "RESULT " + data.optString("test") + " " + data.optString("status") + " " + data.optString("id"));
    }
}
