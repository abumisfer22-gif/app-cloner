package com.mycloner.app;

import com.android.apksig.ApkSigner;
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock;
import com.reandroid.arsc.chunk.xml.ResXmlAttribute;
import com.reandroid.arsc.chunk.xml.ResXmlElement;
import com.reandroid.arsc.value.ValueType;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Turns an APK set (base + splits) into an independent app by giving it a new package name.
 * Only AndroidManifest.xml and the package name inside resources.arsc change; code is untouched.
 */
final class CloneEngine {
    private static final int RES_TABLE = 0x0002, RES_TABLE_PACKAGE = 0x0200;
    private static final int MAX_PACKAGE_LENGTH = 127;

    /** Attributes holding a class name, which may be written relative to the old package. */
    private static final int[] CLASS_ATTRS = {
            android.R.attr.name, android.R.attr.targetActivity, android.R.attr.backupAgent,
            android.R.attr.manageSpaceActivity, android.R.attr.parentActivityName,
            android.R.attr.appComponentFactory, android.R.attr.zygotePreloadName};
    private static final Set<String> CLASS_TAGS = Set.of("application", "activity",
            "activity-alias", "service", "receiver", "provider", "instrumentation");
    private static final int[] PERMISSION_ATTRS = {
            android.R.attr.permission, android.R.attr.readPermission, android.R.attr.writePermission};

    private final String oldPkg, newPkg, label;
    private final IntFunction<String> strings;
    private final PrivateKey key;
    private final X509Certificate cert;
    private final Set<String> ownPermissions = new HashSet<>();

    /** @param strings resolves a string resource id of the original app, or returns null */
    CloneEngine(String oldPkg, String newPkg, String label, IntFunction<String> strings,
                PrivateKey key, X509Certificate cert) {
        if (newPkg.length() > MAX_PACKAGE_LENGTH) throw new IllegalArgumentException("package name too long");
        this.oldPkg = oldPkg;
        this.newPkg = newPkg;
        this.label = label;
        this.strings = strings;
        this.key = key;
        this.cert = cert;
    }

    /** The base APK must come first. */
    List<File> build(List<File> apks, File outDir) throws Exception {
        List<AndroidManifestBlock> manifests = new ArrayList<>();
        for (File apk : apks) {
            AndroidManifestBlock m = readManifest(apk);
            manifests.add(m);
            for (String tag : new String[]{"permission", "permission-group", "permission-tree"}) {
                Iterator<?> it = m.getManifestElement().getElements(tag);
                while (it.hasNext()) {
                    String name = string((ResXmlElement) it.next(), android.R.attr.name);
                    if (name != null) ownPermissions.add(name);
                }
            }
        }
        List<File> out = new ArrayList<>();
        for (int i = 0; i < apks.size(); i++) {
            checkCancelled();
            AndroidManifestBlock m = manifests.get(i);
            patchManifest(m);
            m.refresh();
            File unsigned = new File(outDir, "u" + i + ".apk");
            File signed = new File(outDir, i == 0 ? "base.apk" : "split" + i + ".apk");
            repack(apks.get(i), unsigned, m.getBytes());
            checkCancelled();
            sign(unsigned, signed);
            unsigned.delete();
            out.add(signed);
        }
        return out;
    }

    private static void checkCancelled() throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
    }

    private static AndroidManifestBlock readManifest(File apk) throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry e = zip.getEntry("AndroidManifest.xml");
            if (e == null) throw new IOException("no manifest in " + apk.getName());
            try (InputStream in = zip.getInputStream(e)) {
                return AndroidManifestBlock.load(new ByteArrayInputStream(readAll(in)));
            }
        }
    }

    // ---- manifest -------------------------------------------------------------------------

    private void patchManifest(AndroidManifestBlock m) {
        ResXmlElement root = m.getManifestElement();
        root.removeAttributesWithId(android.R.attr.sharedUserId);
        root.removeAttributesWithId(android.R.attr.sharedUserLabel);
        root.removeElementsIf(e -> "original-package".equals(((ResXmlElement) e).getName()));

        List<ResXmlElement> all = new ArrayList<>();
        Iterator<?> it = root.recursiveElements();
        while (it.hasNext()) all.add((ResXmlElement) it.next());
        for (ResXmlElement e : all) patchElement(e);

        ResXmlAttribute pkg = root.searchAttributeByName("package");
        pkg.setValueAsString(newPkg);
        if (root.searchAttributeByName("split") == null) patchLabel(m);
    }

    private void patchElement(ResXmlElement e) {
        String tag = e.getName();
        if (CLASS_TAGS.contains(tag)) {
            for (int id : CLASS_ATTRS) {
                String v = string(e, id);
                if (v != null && !v.isEmpty()) set(e, id, absoluteClass(v));
            }
            for (int id : PERMISSION_ATTRS) renamePermission(e, id);
            String affinity = string(e, android.R.attr.taskAffinity);
            if (affinity != null && !affinity.isEmpty()) set(e, android.R.attr.taskAffinity, unique(affinity));
        }
        switch (tag) {
            case "application":
                e.removeAttributesWithId(android.R.attr.testOnly);
                break;
            case "provider":
                String authorities = string(e, android.R.attr.authorities);
                if (authorities != null) {
                    StringBuilder sb = new StringBuilder();
                    for (String a : authorities.split(";")) {
                        if (a.isEmpty()) continue;
                        if (sb.length() > 0) sb.append(';');
                        sb.append(unique(a));
                    }
                    set(e, android.R.attr.authorities, sb.toString());
                }
                break;
            case "path-permission":
                for (int id : PERMISSION_ATTRS) renamePermission(e, id);
                break;
            case "permission":
            case "permission-group":
            case "permission-tree":
            case "uses-permission":
            case "uses-permission-sdk-23":
                renamePermission(e, android.R.attr.name);
                renamePermission(e, android.R.attr.permissionGroup);
                break;
            default:
        }
    }

    /** Launchers show the activity label when there is one, so launcher entries are renamed too. */
    private void patchLabel(AndroidManifestBlock m) {
        ResXmlElement app = m.getApplicationElement();
        if (app == null) return;
        app.getOrCreateAndroidAttribute("label", android.R.attr.label).setValueAsString(label);
        for (String tag : new String[]{"activity", "activity-alias"}) {
            Iterator<?> it = app.getElements(tag);
            while (it.hasNext()) {
                ResXmlElement a = (ResXmlElement) it.next();
                if (a.searchAttributeByResourceId(android.R.attr.label) != null && isLauncher(a)) {
                    set(a, android.R.attr.label, label);
                }
            }
        }
    }

    private static boolean isLauncher(ResXmlElement activity) {
        Iterator<?> it = activity.recursiveElements();
        while (it.hasNext()) {
            ResXmlElement e = (ResXmlElement) it.next();
            if (!"category".equals(e.getName())) continue;
            ResXmlAttribute a = e.searchAttributeByResourceId(android.R.attr.name);
            if (a != null && "android.intent.category.LAUNCHER".equals(a.getValueAsString())) return true;
        }
        return false;
    }

    private void renamePermission(ResXmlElement e, int id) {
        String v = string(e, id);
        if (v != null && ownPermissions.contains(v)) set(e, id, unique(v));
    }

    private String absoluteClass(String name) {
        if (name.startsWith(".")) return oldPkg + name;
        return name.indexOf('.') < 0 ? oldPkg + "." + name : name;
    }

    /** Same rule Gradle placeholders follow for names built from the package; others get a suffix. */
    private String unique(String name) {
        if (name.equals(oldPkg)) return newPkg;
        if (name.startsWith(oldPkg + ".")) return newPkg + name.substring(oldPkg.length());
        return name + newPkg.substring(newPkg.lastIndexOf('.'));
    }

    private String string(ResXmlElement e, int id) {
        ResXmlAttribute a = e.searchAttributeByResourceId(id);
        if (a == null) return null;
        if (a.getValueType() == ValueType.REFERENCE) return strings.apply(a.getData());
        return a.getValueAsString();
    }

    private static void set(ResXmlElement e, int id, String value) {
        e.searchAttributeByResourceId(id).setValueAsString(value);
    }

    // ---- resources.arsc -------------------------------------------------------------------

    /** The package chunk stores its name in a fixed 256-byte field, so it is overwritten in place. */
    static void renameTable(byte[] arsc, String oldPkg, String newPkg) {
        ByteBuffer b = ByteBuffer.wrap(arsc).order(ByteOrder.LITTLE_ENDIAN);
        if (arsc.length < 12 || b.getShort(0) != RES_TABLE) return;
        int pos = b.getShort(2) & 0xffff;
        while (pos + 8 <= arsc.length) {
            int size = b.getInt(pos + 4);
            if (size < 8) return;
            if (b.getShort(pos) == RES_TABLE_PACKAGE && pos + 268 <= arsc.length) {
                StringBuilder name = new StringBuilder();
                for (int i = 0; i < 128; i++) {
                    char c = b.getChar(pos + 12 + i * 2);
                    if (c == 0) break;
                    name.append(c);
                }
                if (name.toString().equals(oldPkg)) {
                    for (int i = 0; i < 128; i++) {
                        b.putChar(pos + 12 + i * 2, i < newPkg.length() ? newPkg.charAt(i) : 0);
                    }
                }
            }
            pos += size;
        }
    }

    // ---- packaging ------------------------------------------------------------------------

    private void repack(File in, File out, byte[] manifest) throws Exception {
        Set<String> seen = new HashSet<>();
        try (ZipFile zip = new ZipFile(in);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out), 1 << 16))) {
            zos.setLevel(Deflater.BEST_SPEED);
            byte[] buf = new byte[1 << 16];
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                checkCancelled();
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (e.isDirectory() || isSignature(name) || !seen.add(name)) continue;
                byte[] data = null;
                if (name.equals("AndroidManifest.xml")) {
                    data = manifest;
                } else if (name.equals("resources.arsc")) {
                    try (InputStream is = zip.getInputStream(e)) {
                        data = readAll(is);
                    }
                    renameTable(data, oldPkg, newPkg);
                }
                ZipEntry n = new ZipEntry(name);
                n.setTime(315619200000L); // 1980-01-02, keeps output reproducible
                n.setMethod(e.getMethod());
                if (e.getMethod() == ZipEntry.STORED) {
                    long size = data == null ? e.getSize() : data.length;
                    long crc = e.getCrc();
                    if (data != null) {
                        CRC32 c = new CRC32();
                        c.update(data);
                        crc = c.getValue();
                    }
                    n.setSize(size);
                    n.setCompressedSize(size);
                    n.setCrc(crc);
                }
                zos.putNextEntry(n);
                if (data != null) {
                    zos.write(data);
                } else {
                    try (InputStream is = zip.getInputStream(e)) {
                        copy(is, zos, buf);
                    }
                }
                zos.closeEntry();
            }
        }
    }

    private static boolean isSignature(String name) {
        if (!name.startsWith("META-INF/") || name.indexOf('/', 9) >= 0) return false;
        String n = name.toUpperCase(java.util.Locale.ROOT);
        return n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC")
                || n.equals("META-INF/MANIFEST.MF");
    }

    /** apksig also aligns uncompressed entries, which Android 11+ requires for resources.arsc. */
    private void sign(File in, File out) throws Exception {
        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
                "cloner", key, Collections.singletonList(cert)).build();
        new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(in)
                .setOutputApk(out)
                .setMinSdkVersion(26)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setV4SigningEnabled(false)
                .setAlignmentPreserved(false)
                .build()
                .sign();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out, new byte[1 << 16]);
        return out.toByteArray();
    }

    static void copy(InputStream in, OutputStream out, byte[] buf) throws IOException {
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    }
}
