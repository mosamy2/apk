package com.tasbeeh.kids;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * In-app updater: reads the latest version info, downloads the new APK into the app's
 * cache and hands it to Android's package installer. Copied into the generated Android
 * project by .github/workflows/build-apk.yml.
 */
@CapacitorPlugin(name = "Updater")
public class UpdaterPlugin extends Plugin {
    private static final String ALLOWED_HOST_SUFFIX_1 = "github.com";
    private static final String ALLOWED_HOST_SUFFIX_2 = "githubusercontent.com";
    private volatile boolean downloading = false;

    private static boolean allowed(String url) {
        try {
            URL u = new URL(url);
            String h = u.getHost();
            return "https".equals(u.getProtocol()) && (h.equals(ALLOWED_HOST_SUFFIX_1) || h.endsWith("." + ALLOWED_HOST_SUFFIX_1) || h.endsWith("." + ALLOWED_HOST_SUFFIX_2));
        } catch (Exception e) {
            return false;
        }
    }

    /** Opens a GET connection, following redirects only to allowed https hosts. */
    private static HttpURLConnection open(String url) throws Exception {
        String cur = url;
        for (int i = 0; i < 6; i++) {
            if (!allowed(cur)) throw new Exception("blocked host");
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "tasbeeh-kids-updater");
            c.setRequestProperty("Cache-Control", "no-cache");
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new Exception("redirect without location");
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new Exception("http " + code);
            }
            return c;
        }
        throw new Exception("too many redirects");
    }

    private long installedCode() throws Exception {
        Context ctx = getContext();
        PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }

    @PluginMethod
    public void getInfo(PluginCall call) {
        try {
            Context ctx = getContext();
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            JSObject r = new JSObject();
            r.put("code", installedCode());
            r.put("name", pi.versionName);
            call.resolve(r);
        } catch (Exception e) {
            call.reject("info failed", e);
        }
    }

    /** Fetches a small JSON file (version info) natively, so no CORS rules apply. */
    @PluginMethod
    public void fetchJson(PluginCall call) {
        final String url = call.getString("url");
        if (url == null || !allowed(url)) {
            call.reject("bad url");
            return;
        }
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = open(url);
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bo.write(buf, 0, n);
                    if (bo.size() > 65536) throw new Exception("too large");
                }
                in.close();
                JSObject r = new JSObject();
                r.put("json", new String(bo.toByteArray(), StandardCharsets.UTF_8));
                call.resolve(r);
            } catch (Exception e) {
                call.reject("fetch failed: " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }).start();
    }

    private File apkFile() {
        File dir = new File(getContext().getCacheDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "tasbeeh-kids-update.apk");
    }

    /** Downloads the APK with progress events ("progress": {pct, done, total}) and checks it. */
    @PluginMethod
    public void download(PluginCall call) {
        final String url = call.getString("url");
        final long minCode = call.getLong("minCode", 0L);
        if (url == null || !allowed(url)) {
            call.reject("bad url");
            return;
        }
        if (downloading) {
            call.reject("busy");
            return;
        }
        downloading = true;
        new Thread(() -> {
            HttpURLConnection c = null;
            File out = apkFile();
            File tmp = new File(out.getPath() + ".part");
            try {
                c = open(url);
                long total = c.getContentLengthLong();
                InputStream in = c.getInputStream();
                OutputStream os = new FileOutputStream(tmp);
                byte[] buf = new byte[65536];
                long done = 0;
                int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    done += n;
                    int pct = total > 0 ? (int) (done * 100 / total) : -1;
                    if (pct != lastPct) {
                        lastPct = pct;
                        JSObject p = new JSObject();
                        p.put("pct", pct);
                        p.put("done", done);
                        p.put("total", total);
                        notifyListeners("progress", p);
                    }
                }
                os.close();
                in.close();
                if (total > 0 && done != total) throw new Exception("incomplete");
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) throw new Exception("rename failed");

                PackageManager pm = getContext().getPackageManager();
                int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
                PackageInfo ai = pm.getPackageArchiveInfo(out.getPath(), flags);
                if (ai == null) throw new Exception("not an apk");
                if (!getContext().getPackageName().equals(ai.packageName)) throw new Exception("wrong package");
                long code = Build.VERSION.SDK_INT >= 28 ? ai.getLongVersionCode() : ai.versionCode;
                if (minCode > 0 && code < minCode) throw new Exception("older apk");

                JSObject r = new JSObject();
                r.put("code", code);
                r.put("sameKey", sameSigner(pm, ai));
                call.resolve(r);
            } catch (Exception e) {
                tmp.delete();
                call.reject("download failed: " + e.getMessage());
            } finally {
                downloading = false;
                if (c != null) c.disconnect();
            }
        }).start();
    }

    @SuppressWarnings("deprecation")
    private boolean sameSigner(PackageManager pm, PackageInfo archive) {
        try {
            PackageInfo me;
            Signature[] a, b;
            if (Build.VERSION.SDK_INT >= 28) {
                me = pm.getPackageInfo(getContext().getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
                if (archive.signingInfo == null || me.signingInfo == null) return true;
                a = me.signingInfo.getApkContentsSigners();
                b = archive.signingInfo.getApkContentsSigners();
            } else {
                me = pm.getPackageInfo(getContext().getPackageName(), PackageManager.GET_SIGNATURES);
                a = me.signatures;
                b = archive.signatures;
            }
            if (a == null || b == null) return true;
            return Arrays.equals(a, b);
        } catch (Exception e) {
            return true; // cannot tell: let the installer decide
        }
    }

    @PluginMethod
    public void canInstall(PluginCall call) {
        JSObject r = new JSObject();
        r.put("value", Build.VERSION.SDK_INT < 26 || getContext().getPackageManager().canRequestPackageInstalls());
        call.resolve(r);
    }

    @PluginMethod
    public void openInstallSettings(PluginCall call) {
        try {
            Intent i = Build.VERSION.SDK_INT >= 26
                    ? new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getContext().getPackageName()))
                    : new Intent(Settings.ACTION_SECURITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("settings failed", e);
        }
    }

    /** Opens Android's installer for the downloaded APK. The person confirms with "Install". */
    @PluginMethod
    public void install(PluginCall call) {
        try {
            File f = apkFile();
            if (!f.exists()) {
                call.reject("no file");
                return;
            }
            Context ctx = getContext();
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("install failed: " + e.getMessage());
        }
    }
}
