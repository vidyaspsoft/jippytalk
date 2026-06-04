package com.jippytalk.SecureFileTransfer.Loopback;

import android.content.Context;
import android.util.Log;

import com.jippytalk.Extras;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;

/**
 * In-process replacement for the real backend. Stores ciphertext blobs
 * under {@code cacheDir/sft_loopback/} so the upload/download pipeline
 * can be exercised end-to-end on a single device without any network.
 *
 * <p>Use cases:
 * <ul>
 *   <li>Pre-backend integration testing — verify the full flow works
 *       on the device while the backend is still being built.</li>
 *   <li>Demos / screenshots — no infra needed.</li>
 *   <li>Regression testing — flip {@code setLoopbackMode(true)} on the
 *       engine before running scenarios that should be hermetic.</li>
 * </ul>
 *
 * <p>This is <b>not</b> production-safe — it's purely a test harness.
 * The user-facing engine never persists keys or metadata here; only the
 * encrypted bytes that would otherwise sit on S3.
 */
public final class LoopbackBackend {

    /** URL scheme handled by the loopback download manager. */
    public static final String SCHEME = "loopback://";

    private final File rootDir;

    public LoopbackBackend(Context ctx) {
        this.rootDir = new File(ctx.getCacheDir(), "sft_loopback");
        //noinspection ResultOfMethodCallIgnored
        this.rootDir.mkdirs();
    }

    public File getRootDir() {
        return rootDir;
    }

    /** Creates a clean directory for a new multipart upload. */
    public File startUpload(String uploadId) throws IOException {
        File dir = uploadDir(uploadId);
        if (dir.exists()) {
            File[] kids = dir.listFiles();
            if (kids != null) for (File k : kids) k.delete();
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Could not create loopback upload dir: " + dir);
        }
        return dir;
    }

    /** Writes a part's ciphertext, returns its ETag (SHA-256 base16). */
    public String writePart(String uploadId, int partNumber, byte[] ciphertext)
            throws IOException {
        File partFile = partFile(uploadId, partNumber);
        try (FileOutputStream out = new FileOutputStream(partFile)) {
            out.write(ciphertext);
            out.flush();
        }
        return computeEtag(ciphertext);
    }

    /** Returns the absolute path of part-{n}, or null if it doesn't exist yet. */
    public File getPart(String uploadId, int partNumber) {
        File f = partFile(uploadId, partNumber);
        return f.exists() ? f : null;
    }

    /**
     * Stitches every part file into one ciphertext object and returns
     * the assembled file. Mirrors S3 CompleteMultipartUpload — caller
     * supplies the ETag list; we verify each part's bytes hash to the
     * expected ETag.
     */
    public File complete(String uploadId, String objectKey,
                         int[] partNumbers, String[] expectedEtags) throws IOException {
        File dir = uploadDir(uploadId);
        if (!dir.isDirectory()) {
            throw new IOException("Loopback upload dir missing: " + dir);
        }

        File assembled = objectFile(objectKey);
        File parent    = assembled.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create loopback object dir: " + parent);
        }

        try (FileOutputStream out = new FileOutputStream(assembled)) {
            byte[] buf = new byte[64 * 1024];
            for (int i = 0; i < partNumbers.length; i++) {
                int n = partNumbers[i];
                File pf = partFile(uploadId, n);
                if (!pf.exists()) {
                    throw new IOException("Loopback complete: part " + n + " missing");
                }
                if (expectedEtags != null && expectedEtags[i] != null) {
                    String actual = computeEtagFromFile(pf);
                    if (!expectedEtags[i].equals(actual)) {
                        throw new IOException("Loopback ETag mismatch for part " + n);
                    }
                }
                try (java.io.FileInputStream in = new java.io.FileInputStream(pf)) {
                    int r;
                    while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
                }
            }
            out.flush();
        }

        // Cleanup parts dir.
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) k.delete();
        dir.delete();

        Log.i(Extras.LOG_MESSAGE,
                "Loopback complete: " + objectKey + " (" + assembled.length() + " bytes)");
        return assembled;
    }

    public void abort(String uploadId, String objectKey) {
        File dir = uploadDir(uploadId);
        if (dir.exists()) {
            File[] kids = dir.listFiles();
            if (kids != null) for (File k : kids) k.delete();
            dir.delete();
        }
        File obj = objectFile(objectKey);
        if (obj.exists()) obj.delete();
    }

    public boolean objectExists(String objectKey) {
        return objectFile(objectKey).exists();
    }

    /** Returns the assembled object's File, or null if missing. */
    public File getObjectFile(String objectKey) {
        File f = objectFile(objectKey);
        return f.exists() ? f : null;
    }

    /**
     * Reads a byte range from the assembled object — mirrors
     * S3 GetObject with Range header.
     */
    public byte[] readRange(String objectKey, long start, long endInclusive)
            throws IOException {
        File f = objectFile(objectKey);
        if (!f.exists()) {
            throw new IOException("Loopback range read: object missing " + objectKey);
        }
        if (start < 0 || endInclusive < start || endInclusive >= f.length()) {
            throw new IOException("Loopback range out of bounds: " + start + "-" + endInclusive
                    + " (length " + f.length() + ")");
        }
        int len = (int) (endInclusive - start + 1);
        byte[] buf = new byte[len];
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            raf.seek(start);
            raf.readFully(buf, 0, len);
        }
        return buf;
    }

    /** Reads the whole object — used for thumbnails. */
    public byte[] readAll(String objectKey) throws IOException {
        File f = objectFile(objectKey);
        if (!f.exists()) {
            throw new IOException("Loopback readAll: object missing " + objectKey);
        }
        byte[] buf = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int read = 0, n;
            while (read < buf.length && (n = in.read(buf, read, buf.length - read)) != -1) {
                read += n;
            }
        }
        return buf;
    }

    /** Writes a single small blob (used for the thumbnail upload helper). */
    public String writeBlob(byte[] data, String preferredName) throws IOException {
        File parent = new File(rootDir, "blobs");
        if (!parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create loopback blob dir");
        }
        File f = new File(parent, preferredName + "_" + System.currentTimeMillis() + ".bin");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
        return "blobs/" + f.getName();
    }

    public File getBlobFile(String objectKey) {
        return new File(rootDir, objectKey);
    }

    // -------------------- Path helpers ---------------------

    private File uploadDir(String uploadId) {
        return new File(rootDir, "uploads/" + sanitise(uploadId));
    }

    private File partFile(String uploadId, int partNumber) {
        return new File(uploadDir(uploadId), "part-" + partNumber + ".bin");
    }

    private File objectFile(String objectKey) {
        return new File(rootDir, "objects/" + sanitise(objectKey) + ".bin");
    }

    private String sanitise(String s) {
        return s.replace('/', '_').replace('\\', '_');
    }

    // -------------------- ETag helpers ---------------------

    private static String computeEtag(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(bytes);
            return "\"" + bytesToHex(h) + "\"";   // S3 wraps ETags in quotes
        } catch (Exception e) {
            return "\"loopback\"";
        }
    }

    private static String computeEtagFromFile(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            }
            return "\"" + bytesToHex(md.digest()) + "\"";
        } catch (java.security.NoSuchAlgorithmException nsa) {
            throw new IOException(nsa);
        }
    }

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
