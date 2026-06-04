package com.jippytalk.SecureFileTransfer.Security;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;

/**
 * Heuristic root / tampering detection. The SOW (§ Security Hardening)
 * requires a root-detection check; the receiver-side use is to refuse to
 * export decrypted files into a rooted device's storage where another app
 * could read them as root.
 *
 * <p><b>This is NOT a security boundary.</b> A determined attacker can
 * always defeat client-side root detection — Magisk Hide, Frida bypass,
 * Xposed modules, etc. Treat the result as a soft signal: log it, refuse
 * to enable particularly sensitive features, prompt the user, but do not
 * rely on it for confidentiality.
 *
 * <p>Checks performed (each on its own returns a boolean — final
 * decision combines them with OR):
 * <ol>
 *   <li>{@link #isTestKeysBuild()} — userdebug / test-keys build</li>
 *   <li>{@link #suBinaryExists()} — common su locations</li>
 *   <li>{@link #knownRootPackagesInstalled(Context)} — Magisk, SuperSU,
 *       Kingo, Chainfire</li>
 *   <li>{@link #busyboxBinaryExists()} — root-tooling marker</li>
 *   <li>{@link #suExecutable()} — try to actually run {@code which su}</li>
 * </ol>
 */
public final class RootDetector {

    private static final String[] SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/system/su",
            "/data/local/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/system/sbin/su",
            "/vendor/bin/su",
    };

    private static final String[] BUSYBOX_PATHS = {
            "/sbin/busybox",
            "/system/bin/busybox",
            "/system/xbin/busybox",
            "/data/local/busybox",
    };

    private static final String[] KNOWN_ROOT_PACKAGES = {
            "com.topjohnwu.magisk",
            "eu.chainfire.supersu",
            "com.koushikdutta.superuser",
            "com.kingouser.com",
            "com.noshufou.android.su",
            "com.thirdparty.superuser",
            "com.yellowes.su",
            "com.koushikdutta.rommanager",
            "com.dimonvideo.luckypatcher",
            "com.chelpus.lackypatch",
            "com.ramdroid.appquarantine",
    };

    private RootDetector() { /* static utility */ }

    /** Aggregate result — true if any heuristic fires. */
    public static boolean isLikelyRooted(Context context) {
        return isTestKeysBuild()
                || suBinaryExists()
                || busyboxBinaryExists()
                || knownRootPackagesInstalled(context)
                || suExecutable();
    }

    // -------------------- Individual checks ---------------------

    public static boolean isTestKeysBuild() {
        String tags = Build.TAGS;
        return tags != null && tags.contains("test-keys");
    }

    public static boolean suBinaryExists() {
        for (String p : SU_PATHS) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    public static boolean busyboxBinaryExists() {
        for (String p : BUSYBOX_PATHS) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    public static boolean knownRootPackagesInstalled(Context context) {
        PackageManager pm = context.getPackageManager();
        if (pm == null) return false;
        for (String pkg : KNOWN_ROOT_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return true;
            } catch (PackageManager.NameNotFoundException ignored) {
                // not installed → keep checking
            }
        }
        return false;
    }

    public static boolean suExecutable() {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{ "which", "su" });
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line != null && !line.isEmpty();
            }
        } catch (IOException e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }
}
