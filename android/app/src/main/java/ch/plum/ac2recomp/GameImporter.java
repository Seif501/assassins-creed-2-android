
package ch.plum.ac2recomp;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.StatFs;
import android.provider.DocumentsContract;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class GameImporter {

    static final String EXE_SHA256 =
            "a4ba454b0e2a9190a42db631574b694cc0dbdcec750106c1b0364b70a6e4d17e";

    static final String MARKER = ".import-ok";

    private static final String EXE_NAME = "AssassinsCreedIIGame.exe";
    private static final long RESERVED_BYTES = 200L << 20;
    private static final int BUFFER_SIZE = 1 << 20;

    interface Progress {
        void update(String file, long done, long total, long bytesPerSecond);
    }

    static final class Result {
        final boolean ok;
        final String message;
        final int files;
        final long bytes;

        Result(boolean ok, String message, int files, long bytes) {
            this.ok = ok;
            this.message = message;
            this.files = files;
            this.bytes = bytes;
        }
    }

    private final ContentResolver cr;
    private final File dest;
    private final Progress progress;

    private volatile boolean cancelled;

    private long done;
    private long total;
    private long t0;
    private long lastUi;

    private final byte[] buf = new byte[BUFFER_SIZE];

    GameImporter(ContentResolver cr, File dest, Progress progress) {
        this.cr = cr;
        this.dest = dest;
        this.progress = progress;
    }

    void cancel() {
        cancelled = true;
    }

    private boolean isExe(String rel) {
        return EXE_NAME.equalsIgnoreCase(rel);
    }

    private static long addSafe(long a, long b) {
        if (b > Long.MAX_VALUE - a) return Long.MAX_VALUE;
        return a + b;
    }

    /**
     * Checks whether a relative game path is required.
     */
    static boolean wanted(String rel) {
        if (rel == null || rel.isEmpty()) return false;

        String normalized = rel.replace('\\', '/');

        if (normalized.startsWith("/") || normalized.contains("\u0000")) {
            return false;
        }

        String[] parts = normalized.split("/");

        for (String part : parts) {
            if (part.equals("..") || part.equals(".")) return false;
            if (part.isEmpty()) return false;
        }

        String l = normalized.toLowerCase(Locale.ROOT);

        if (l.startsWith("resources/")
                || l.startsWith("videos/")
                || l.startsWith("sounddata/")) {
            return !l.endsWith("/");
        }

        if (l.contains("/")) return false;

        return l.equals(EXE_NAME.toLowerCase(Locale.ROOT))
                || l.endsWith(".forge")
                || l.endsWith(".map")
                || l.endsWith(".lang")
                || l.endsWith(".dll");
    }

    static boolean installed(File dir) {
        return new File(dir, EXE_NAME).isFile()
                && new File(dir, "DataPC.forge").isFile();
    }

    static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");

            byte[] b = new byte[1 << 16];
            int n;

            while ((n = in.read(b)) != -1) {
                if (n > 0) md.update(b, 0, n);
            }

            StringBuilder sb = new StringBuilder();

            for (byte x : md.digest()) {
                sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
            }

            return sb.toString();

        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    static long freeBytes(File dir) {
        if (!dir.exists() && !dir.mkdirs()) return 0;

        try {
            StatFs s = new StatFs(dir.getAbsolutePath());
            return s.getAvailableBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    private void begin(long expectedTotal) {
        cancelled = false;
        done = 0;
        total = expectedTotal;
        t0 = System.nanoTime();
        lastUi = 0;

        new File(dest, MARKER).delete();
    }

    /**
     * Ensures output paths cannot escape the game directory.
     */
    private File outputFile(String rel) throws IOException {
        if (!wanted(rel)) {
            throw new IOException("Invalid game path: " + rel);
        }

        File root = dest.getCanonicalFile();
        File out = new File(root, rel).getCanonicalFile();

        String rootPath = root.getPath() + File.separator;

        if (!out.getPath().startsWith(rootPath)) {
            throw new IOException("Unsafe output path: " + rel);
        }

        return out;
    }

    // ------------------------------------------------------------
    // SAF FOLDER IMPORT
    // ------------------------------------------------------------

    private static final class Doc {
        String id;
        String rel;
        long size;
    }

    private List<Doc> list(
            Uri tree,
            String docId,
            String rel,
            int depth,
            List<Doc> out
    ) throws IOException {

        if (depth > 8) return out;

        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                tree, docId
        );

        try (Cursor c = cr.query(
                children,
                new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                },
                null,
                null,
                null
        )) {

            if (c == null) {
                throw new IOException("Cannot read selected folder");
            }

            while (c.moveToNext()) {
                if (cancelled) {
                    throw new IOException("Import cancelled");
                }

                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);

                if (name == null || name.isEmpty()) continue;

                String r = rel.isEmpty()
                        ? name
                        : rel + "/" + name;

                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    list(tree, id, r, depth + 1, out);
                } else {
                    Doc d = new Doc();
                    d.id = id;
                    d.rel = r;
                    d.size = c.isNull(3) ? -1 : c.getLong(3);

                    out.add(d);
                }
            }
        }

        return out;
    }

    Result importTree(Uri tree) {
        int n = 0;

        try {
            String rootId = DocumentsContract.getTreeDocumentId(tree);

            List<Doc> all = list(
                    tree, rootId, "", 0, new ArrayList<>()
            );

            String prefix = findPrefix(all);

            if (prefix == null) {
                return new Result(
                        false,
                        S.t(R.string.imp_no_exe_dir),
                        0,
                        0
                );
            }

            List<Doc> files = new ArrayList<>();
            total = 0;

            for (Doc d : all) {
                if (!d.rel.startsWith(prefix)) continue;

                String rel = d.rel.substring(prefix.length());

                if (!wanted(rel)) continue;

                if (isExe(rel)) rel = EXE_NAME;

                d.rel = rel;
                files.add(d);

                if (d.size > 0) {
                    total = addSafe(total, d.size);
                }
            }

            // Validate the executable before copying the large archives.
            files.sort((a, b) ->
                    Boolean.compare(
                            !isExe(a.rel),
                            !isExe(b.rel)
                    )
            );

            long need = 0;

            for (Doc d : files) {
                File f = outputFile(d.rel);

                // Always copy the EXE so the selected source is verified.
                if (!isExe(d.rel)
                        && f.isFile()
                        && d.size >= 0
                        && f.length() == d.size) {
                    continue;
                }

                if (d.size > 0) {
                    need = addSafe(need, d.size);
                }
            }

            long available = freeBytes(dest);

            if (need > Math.max(0, available - RESERVED_BYTES)) {
                return new Result(
                        false,
                        S.f(
                                R.string.imp_no_space,
                                need / 1e9,
                                available / 1e9
                        ),
                        0,
                        0
                );
            }

            begin(total);

            for (Doc d : files) {
                if (cancelled) {
                    return new Result(
                            false,
                            S.t(R.string.imp_cancelled),
                            n,
                            done
                    );
                }

                File out = outputFile(d.rel);

                if (!isExe(d.rel)
                        && out.isFile()
                        && d.size >= 0
                        && out.length() == d.size) {

                    if (d.size > 0) done += d.size;

                    tick(d.rel);
                    n++;
                    continue;
                }

                if (d.size > 0
                        && freeBytes(dest) < d.size + RESERVED_BYTES) {
                    return new Result(
                            false,
                            S.f(
                                    R.string.imp_no_space,
                                    d.size / 1e9,
                                    freeBytes(dest) / 1e9
                            ),
                            n,
                            done
                    );
                }

                Uri document = DocumentsContract.buildDocumentUriUsingTree(
                        tree, d.id
                );

                InputStream in = cr.openInputStream(document);

                if (in == null) {
                    throw new IOException("Cannot open " + d.rel);
                }

                try (InputStream source = in) {
                    copy(source, out, d.rel);
                }

                n++;

                if (isExe(d.rel)) {
                    Result bad = checkExe();
                    if (bad != null) return bad;
                }
            }

            return finish(n);

        } catch (Exception e) {
            if (cancelled) {
                return new Result(
                        false,
                        S.t(R.string.imp_cancelled),
                        n,
                        done
                );
            }

            return new Result(
                    false,
                    S.f(R.string.imp_failed, e.getMessage()),
                    n,
                    done
            );
        }
    }

    private static String findPrefix(List<Doc> all) {
        String best = null;

        for (Doc d : all) {
            String l = d.rel.toLowerCase(Locale.ROOT);

            String exe = EXE_NAME.toLowerCase(Locale.ROOT);

            if (l.equals(exe) || l.endsWith("/" + exe)) {
                int slash = d.rel.lastIndexOf('/');

                String p = slash < 0
                        ? ""
                        : d.rel.substring(0, slash + 1);

                if (best == null || p.length() < best.length()) {
                    best = p;
                }
            }
        }

        return best;
    }

    // ------------------------------------------------------------
    // ZIP IMPORT
    // ------------------------------------------------------------

    Result importZip(Uri zip, long zipSize) {
        int n = 0;
        boolean sawExe = false;

        try {
            begin(zipSize > 0 ? zipSize : 0);

            InputStream raw = cr.openInputStream(zip);

            if (raw == null) {
                throw new IOException("Cannot open ZIP file");
            }

            CountingStream counted;

            try (InputStream source = raw) {
                counted = new CountingStream(
                        new BufferedInputStream(source, BUFFER_SIZE)
                );

                try (ZipInputStream zin = new ZipInputStream(counted)) {
                    ZipEntry e;

                    while ((e = zin.getNextEntry()) != null) {
                        if (cancelled) {
                            return new Result(
                                    false,
                                    S.t(R.string.imp_cancelled),
                                    n,
                                    done
                            );
                        }

                        if (e.isDirectory()) continue;

                        String rel = strip(
                                e.getName().replace('\\', '/')
                        );

                        if (rel == null || !wanted(rel)) continue;

                        if (isExe(rel)) rel = EXE_NAME;

                        File out = outputFile(rel);

                        // Always validate the executable from the ZIP.
                        boolean executable = isExe(rel);

                        if (!executable
                                && out.isFile()
                                && e.getSize() >= 0
                                && out.length() == e.getSize()) {

                            n++;
                            continue;
                        }

                        long entrySize = e.getSize();

                        if (entrySize >= 0
                                && freeBytes(dest)
                                < entrySize + RESERVED_BYTES) {

                            return new Result(
                                    false,
                                    S.f(
                                            R.string.imp_no_space,
                                            entrySize / 1e9,
                                            freeBytes(dest) / 1e9
                                    ),
                                    n,
                                    done
                            );
                        }

                        copyZip(zin, out, rel, counted, entrySize);

                        n++;

                        if (executable) {
                            sawExe = true;

                            Result bad = checkExe();
                            if (bad != null) return bad;
                        }
                    }
                }
            }

            done = Math.max(done, counted.count);

            if (!sawExe
                    && !new File(dest, EXE_NAME).isFile()) {
                return new Result(
                        false,
                        S.t(R.string.imp_no_exe_zip),
                        n,
                        done
                );
            }

            return finish(n);

        } catch (Exception e) {
            if (cancelled) {
                return new Result(
                        false,
                        S.t(R.string.imp_cancelled),
                        n,
                        done
                );
            }

            return new Result(
                    false,
                    S.f(R.string.imp_failed, e.getMessage()),
                    n,
                    done
            );
        }
    }

    /**
     * Removes unnecessary leading folders from ZIP entries.
     */
    private static String strip(String name) {
        if (name == null || name.isEmpty()) return null;

        String s = name;

        while (true) {
            if (s.startsWith("/")) {
                s = s.substring(1);
                continue;
            }

            String first = s.contains("/")
                    ? s.substring(0, s.indexOf('/'))
                    : s;

            String l = first.toLowerCase(Locale.ROOT);

            if (l.equals("resources")
                    || l.equals("videos")
                    || l.equals("sounddata")) {
                return s;
            }

            if (!s.contains("/")) {
                return wanted(s) ? s : null;
            }

            s = s.substring(s.indexOf('/') + 1);

            if (s.isEmpty()) return null;
        }
    }

    private static final class CountingStream extends FilterInputStream {
        long count;

        CountingStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int r = super.read();

            if (r >= 0) count++;

            return r;
        }

        @Override
        public int read(byte[] b, int o, int l) throws IOException {
            int r = super.read(b, o, l);

            if (r > 0) count += r;

            return r;
        }

        @Override
        public long skip(long n) throws IOException {
            long r = super.skip(n);

            if (r > 0) count += r;

            return r;
        }
    }

    // ------------------------------------------------------------
    // COMMON COPY FUNCTIONS
    // ------------------------------------------------------------

    private void copy(
            InputStream in,
            File out,
            String rel
    ) throws IOException {

        File parent = out.getParentFile();

        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }

        File part = new File(out.getPath() + ".part");

        try (OutputStream o = new FileOutputStream(part)) {
            int k;

            while ((k = in.read(buf)) != -1) {
                if (cancelled) {
                    throw new IOException("Import cancelled");
                }

                if (k == 0) continue;

                if (freeBytes(dest) < RESERVED_BYTES) {
                    throw new IOException("Not enough free storage");
                }

                o.write(buf, 0, k);

                done = addSafe(done, k);

                tick(rel);
            }

            o.flush();
        }

        replaceFile(part, out);
    }

    private void copyZip(
            ZipInputStream in,
            File out,
            String rel,
            CountingStream counted,
            long expectedSize
    ) throws IOException {

        File parent = out.getParentFile();

        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }

        File part = new File(out.getPath() + ".part");

        long extracted = 0;
        long lastSpaceCheck = 0;

        try (OutputStream o = new FileOutputStream(part)) {
            int k;

            while ((k = in.read(buf)) != -1) {
                if (cancelled) {
                    throw new IOException("Import cancelled");
                }

                if (k == 0) continue;

                extracted = addSafe(extracted, k);

                // Check storage periodically, including ZIP entries
                // whose uncompressed size is unknown.
                if (extracted - lastSpaceCheck >= (8L << 20)) {
                    if (freeBytes(dest) < RESERVED_BYTES) {
                        throw new IOException("Not enough free storage");
                    }

                    lastSpaceCheck = extracted;
                }

                if (expectedSize >= 0 && extracted > expectedSize) {
                    throw new IOException("Invalid ZIP entry size: " + rel);
                }

                o.write(buf, 0, k);

                done = counted.count;

                tick(rel);
            }

            o.flush();
        }

        if (expectedSize >= 0 && extracted != expectedSize) {
            throw new IOException("Incomplete ZIP entry: " + rel);
        }

        replaceFile(part, out);
    }

    private static void replaceFile(
            File part,
            File out
    ) throws IOException {

        if (out.exists() && !out.delete()) {
            throw new IOException("Cannot replace " + out);
        }

        if (!part.renameTo(out)) {
            throw new IOException("Cannot move imported file: " + out);
        }
    }

    // ------------------------------------------------------------
    // PROGRESS
    // ------------------------------------------------------------

    private void tick(String rel) {
        if (progress == null) return;

        long now = System.nanoTime();

        if (now - lastUi < 150_000_000L && done < total) {
            return;
        }

        lastUi = now;

        double seconds = (now - t0) / 1e9;

        long speed = seconds > 0.5
                ? (long) (done / seconds)
                : 0;

        progress.update(rel, done, total, speed);
    }

    // ------------------------------------------------------------
    // VALIDATION AND FINISH
    // ------------------------------------------------------------

    private Result checkExe() throws IOException {
        File exe = new File(dest, EXE_NAME);

        if (!exe.isFile()) {
            return new Result(
                    false,
                    S.t(R.string.imp_incomplete),
                    0,
                    done
            );
        }

        String hash = sha256(exe);

        if (!EXE_SHA256.equalsIgnoreCase(hash)) {
            exe.delete();

            new File(dest, MARKER).delete();

            return new Result(
                    false,
                    S.f(
                            R.string.imp_wrong_exe,
                            EXE_SHA256.substring(0, 12),
                            hash.substring(0, 12)
                    ),
                    0,
                    done
            );
        }

        return null;
    }

    private Result finish(int n) throws IOException {
        if (cancelled) {
            return new Result(
                    false,
                    S.t(R.string.imp_cancelled),
                    n,
                    done
            );
        }

        if (!installed(dest)) {
            return new Result(
                    false,
                    S.t(R.string.imp_incomplete),
                    n,
                    done
            );
        }

        Result bad = checkExe();

        if (bad != null) return bad;

        File marker = new File(dest, MARKER);

        try (FileOutputStream o = new FileOutputStream(marker)) {
            String data =
                    "sha256=" + EXE_SHA256 + "\n"
                    + "files=" + n + "\n"
                    + "bytes=" + done + "\n";

            o.write(data.getBytes("UTF-8"));
            o.flush();
            o.getFD().sync();
        }

        return new Result(
                true,
                S.f(
                        R.string.imp_done,
                        n,
                        done / 1e9
                ),
                n,
                done
        );
    }
}
