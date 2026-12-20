package relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * GitHub Releases as the frame store for ChanXConnector.
 *
 * Each pairing code owns ONE release. The release is created on first use,
 * an empty placeholder tag (cx-CODE) is created once, and every new frame is
 * added as a new asset named frame-&lt;millis&gt;.json. GitHub serves release assets
 * with immutable content and long cache headers, so a fresh asset name is what
 * makes "new frame" observable to a subscriber who polls the release.
 *
 * The relay daemon creates the release and prunes old assets; the apps only
 * read. Java 8 APIs only, no dependencies.
 */
final class GhFrameStore {

    private final String token;
    private final String owner;
    private final String repo;
    private final String tagPrefix;

    GhFrameStore(String token, String owner, String repo, String tagPrefix) {
        this.token = token;
        this.owner = owner;
        this.repo = repo;
        this.tagPrefix = tagPrefix == null || tagPrefix.length() == 0 ? "cx-" : tagPrefix;
    }

    static GhFrameStore fromEnv() {
        String token = env("GITHUB_TOKEN", env("GH_TOKEN", null));
        String repo = env("GH_REPO", env("GITHUB_REPOSITORY", "july20delete-cpu/ChanXConnectorRelay"));
        String prefix = env("GH_TAG_PREFIX", "cx-");
        int slash = repo.indexOf('/');
        String owner = slash > 0 ? repo.substring(0, slash) : repo;
        String name = slash > 0 ? repo.substring(slash + 1) : "ChanXConnectorRelay";
        return new GhFrameStore(token, owner, name, prefix);
    }

    private static String env(String a, String b) {
        String v = System.getenv(a);
        if (v == null || v.length() == 0) v = b;
        return v;
    }

    boolean enabled() {
        return token != null && token.length() > 0;
    }

    String tagFor(String code) {
        return tagPrefix + code;
    }

    /** Uploads one frame as a new asset. Returns the bundle of URLs GitHub gave us. */
    PutResult putFrame(String code, String frameJson) throws IOException {
        String tag = tagFor(code);
        long releaseId = ensureRelease(tag);
        String stamp = Long.toString(System.currentTimeMillis());
        String asset = "frame-" + stamp + ".json";
        String downloadUrl = uploadAsset(releaseId, asset, frameJson);
        pruneOldAssets(releaseId, 24);
        return new PutResult(releaseId, asset, downloadUrl);
    }

    static final class PutResult {
        final long releaseId;
        final String asset;
        final String url;

        PutResult(long releaseId, String asset, String url) {
            this.releaseId = releaseId;
            this.asset = asset;
            this.url = url;
        }
    }

    // ------------------------------------------------------------------

    long findRelease(String tag) throws IOException {
        Resp r = request("GET", "https://api.github.com/repos/" + owner + "/" + repo
                + "/releases/tags/" + URLEncoder.encode(tag, "UTF-8"), null);
        if (r.status == 200) return numAt(r.body, "\"id\"");
        return -1L;
    }

    long ensureRelease(String tag) throws IOException {
        long id = findRelease(tag);
        if (id > 0) return id;
        String body = "{\"tag_name\":\"" + esc(tag) + "\",\"name\":\"" + esc(tag)
                + "\",\"prerelease\":true,\"draft\":false}";
        Resp r = request("POST", "https://api.github.com/repos/" + owner + "/" + repo + "/releases", body);
        if (r.status == 201 || r.status == 200) return numAt(r.body, "\"id\"");
        if (r.status == 422) {
            id = findRelease(tag);
            if (id > 0) return id;
        }
        throw new IOException("github release " + tag + " -> " + r.status + " " + r.body);
    }

    private String uploadAsset(long releaseId, String name, String data) throws IOException {
        String boundary = "----chanx" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n").getBytes("UTF-8"));
        body.write(("Content-Disposition: form-data; name=\"name\"\r\n\r\n" + name + "\r\n")
                .getBytes("UTF-8"));
        body.write(("--" + boundary + "\r\n").getBytes("UTF-8"));
        body.write(("Content-Disposition: form-data; name=\"data\"; filename=\"" + name
                + "\"\r\n").getBytes("UTF-8"));
        body.write("Content-Type: application/json\r\n\r\n".getBytes("UTF-8"));
        body.write(data.getBytes("UTF-8"));
        body.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));

        HttpURLConnection c = (HttpURLConnection) new URL("https://uploads.github.com/repos/"
                + owner + "/" + repo + "/releases/" + releaseId + "/assets?name="
                + URLEncoder.encode(name, "UTF-8")).openConnection();
        c.setRequestMethod("POST");
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "ChanXConnectorRelay");
        c.setConnectTimeout(20000);
        c.setReadTimeout(40000);
        c.setDoOutput(true);
        OutputStream os = c.getOutputStream();
        os.write(body.toByteArray());
        os.close();
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = in == null ? "" : new String(readAll(in), "UTF-8");
        c.disconnect();
        if (status != 201 && status != 200) {
            throw new IOException("github asset " + name + " -> " + status + " " + resp);
        }
        return strAt(resp, "\"browser_download_url\"");
    }

    /** Keeps the newest `keep` frame-*.json assets of a release. */
    private void pruneOldAssets(long releaseId, int keep) {
        try {
            Resp r = request("GET", "https://api.github.com/repos/" + owner + "/" + repo
                    + "/releases/" + releaseId + "/assets?per_page=100", null);
            if (r.status != 200) return;
            java.util.List<long[]> ids = new java.util.ArrayList<long[]>();
            int i = 0;
            while (true) {
                int a = r.body.indexOf("\"name\"", i);
                if (a < 0) break;
                int q1 = r.body.indexOf('"', r.body.indexOf(':', a) + 1);
                int q2 = r.body.indexOf('"', q1 + 1);
                if (q1 < 0 || q2 < 0) break;
                String name = r.body.substring(q1 + 1, q2);
                int idIdx = r.body.indexOf("\"id\"", i);
                if (idIdx >= 0 && idIdx < a) {
                    long id = numAt(r.body.substring(idIdx), "\"id\"");
                    if (name.startsWith("frame-") && id > 0) ids.add(new long[]{id});
                }
                i = q2 + 1;
            }
            // assets come back newest first; delete everything past `keep`
            for (int k = keep; k < ids.size(); k++) {
                request("DELETE", "https://api.github.com/repos/" + owner + "/" + repo
                        + "/releases/assets/" + ids.get(k)[0], null);
            }
        } catch (Throwable ignored) {
        }
    }

    private Resp request(String method, String url, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "ChanXConnectorRelay");
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.close();
        }
        int status = c.getResponseCode();
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        String resp = in == null ? "" : new String(readAll(in), "UTF-8");
        c.disconnect();
        return new Resp(status, resp);
    }

    static final class Resp {
        final int status;
        final String body;

        Resp(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    private static long numAt(String json, String key) {
        int at = json.indexOf(key);
        if (at < 0) return -1L;
        int i = json.indexOf(':', at + key.length());
        if (i < 0) return -1L;
        i++;
        while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\n')) i++;
        int s = i;
        while (i < json.length() && Character.isDigit(json.charAt(i))) i++;
        if (i <= s) return -1L;
        try {
            return Long.parseLong(json.substring(s, i));
        } catch (NumberFormatException t) {
            return -1L;
        }
    }

    private static String strAt(String json, String key) {
        int at = json.indexOf(key);
        if (at < 0) return "";
        int c = json.indexOf(':', at + key.length());
        if (c < 0) return "";
        int q1 = json.indexOf('"', c + 1);
        if (q1 < 0) return "";
        int q2 = json.indexOf('"', q1 + 1);
        if (q2 < 0) return "";
        return json.substring(q1 + 1, q2);
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}