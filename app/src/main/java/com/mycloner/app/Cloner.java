package com.mycloner.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.security.auth.x500.X500Principal;

/** Android side of cloning: naming, signing key and installation. */
final class Cloner {
    static final String ACTION_STATUS = "com.mycloner.app.INSTALL_STATUS";
    private static final String KEY_ALIAS = "clone-signing-key";
    private static final Pattern CLONE = Pattern.compile("(.+)\\.mycopy(\\d+)");

    private Cloner() {}

    static String clonePackage(String pkg, int number) {
        return pkg + ".mycopy" + number;
    }

    /** Original package of a clone, or null when pkg is not a clone. */
    static String originalOf(String pkg) {
        Matcher m = CLONE.matcher(pkg);
        return m.matches() ? m.group(1) : null;
    }

    static int numberOf(String pkg) {
        Matcher m = CLONE.matcher(pkg);
        return m.matches() ? Integer.parseInt(m.group(2)) : 0;
    }

    static List<File> build(Context c, ApplicationInfo app, int number, String label, File dir) throws Exception {
        List<File> apks = new ArrayList<>();
        apks.add(new File(app.sourceDir));
        if (app.splitSourceDirs != null) for (String s : app.splitSourceDirs) apks.add(new File(s));

        long total = 0;
        for (File f : apks) total += f.length();
        if (dir.getUsableSpace() < total * 4) throw new IOException(c.getString(R.string.no_space));

        Resources res = c.getPackageManager().getResourcesForApplication(app);
        KeyStore.PrivateKeyEntry k = signingKey();
        return new CloneEngine(app.packageName, clonePackage(app.packageName, number), label, id -> {
            try {
                return res.getString(id);
            } catch (Resources.NotFoundException e) {
                return null;
            }
        }, k.getPrivateKey(), (X509Certificate) k.getCertificate()).build(apks, dir);
    }

    /** One key per device, so a clone can be updated later by building it again. */
    private static synchronized KeyStore.PrivateKeyEntry signingKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .setCertificateSubject(new X500Principal("CN=App Clone"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(new Date(0))
                    .setCertificateNotAfter(new Date(4102444800000L))
                    .build());
            g.generateKeyPair();
        }
        return new KeyStore.PrivateKeyEntry((PrivateKey) ks.getKey(KEY_ALIAS, null),
                new java.security.cert.Certificate[]{ks.getCertificate(KEY_ALIAS)});
    }

    /** Starts an install; the result arrives as an ACTION_STATUS broadcast. Returns the session id. */
    static int install(Context c, String pkg, List<File> apks) throws IOException {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(pkg);
        p.setInstallReason(PackageManager.INSTALL_REASON_USER);
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            byte[] buf = new byte[1 << 16];
            for (File f : apks) {
                try (InputStream in = new FileInputStream(f);
                     OutputStream out = s.openWrite(f.getName(), 0, f.length())) {
                    CloneEngine.copy(in, out, buf);
                    s.fsync(out);
                }
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(c, id,
                    new Intent(ACTION_STATUS).setPackage(c.getPackageName()), flags).getIntentSender());
        } catch (IOException | RuntimeException e) {
            try { pi.abandonSession(id); } catch (RuntimeException ignored) { }
            throw e;
        }
        return id;
    }
}
