package mtn.tool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * MTN-FABRIC-001: relocate the bundled ASM 5.0.3 ({@code org/objectweb/asm/**}) inside the
 * transformer jar to the isolated namespace {@code mtn/internal/asm5/org/objectweb/asm/**} so no
 * {@code org/objectweb/asm.*} class remains on the Fabric game classpath (which supplies ASM 9 for
 * 1.21.1). Pure bytecode constant-pool rewrite - no ASM dependency, so the tool can run before
 * ASM 5 is relocated. The same boundary rule is mirrored at run time by
 * {@code example.phantom.launch.Asm5Rename}, which re-applies the rewrite idempotently to any
 * 1.7.10 class that still references {@code org/objectweb/asm.*}.
 *
 * <p>Boundary rule (identity of the build-time and run-time passes):
 * <pre>
 *   match "org/objectweb/asm" when  (prev == start | prev == 'L')  AND  (next == '/' | next == ';' | end)
 * </pre>
 * This rewrites Class/super/owner/descriptor references and LDC internal-name strings, and never
 * double-remaps an already-relocated name (in {@code mtn/internal/asm5/org/objectweb/asm} the
 * "org" is preceded by '/', which is not in {start, 'L'}).
 */
public final class RelocateAsm {

    private static final byte[] OLD = "org/objectweb/asm".getBytes();
    private static final byte[] NEW = "mtn/internal/asm5/org/objectweb/asm".getBytes();

    private RelocateAsm() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            System.err.println("usage: RelocateAsm <asm-all-in.jar> <relocated-out.jar>");
            System.exit(2);
        }
        relocateJar(new File(args[0]), new File(args[1]));
        System.out.println("RelocateAsm: " + args[0] + " -> " + args[1]);
    }

    /** Rewrite every {@code org/objectweb/asm/**} entry to {@code mtn/internal/asm5/...}. */
    public static void relocateJar(File in, File out) throws IOException {
        Manifest mf = new Manifest();
        mf.getMainAttributes().putValue("Manifest-Version", "1.0");
        mf.getMainAttributes().putValue("Implementation-Title", "mtn-internal-asm5");
        mf.getMainAttributes().putValue("Implementation-Version", "5.0.3");
        try (JarFile jf = new JarFile(in);
             JarOutputStream jos = new JarOutputStream(new FileOutputStream(out), mf)) {
            java.util.Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                String name = e.getName();
                if (e.isDirectory()) continue;
                if (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA")) continue;
                if (name.equals("META-INF/MANIFEST.MF")) continue;
                byte[] bytes = readFully(jf.getInputStream(e));
                String outName = name;
                if (name.startsWith("org/objectweb/asm")) {
                    outName = "mtn/internal/asm5/" + name;
                    if (name.endsWith(".class")) bytes = remapClass(bytes);
                } else if (name.startsWith("mtn/internal/asm5/")) {
                    // re-run safety: already-relocated input keeps its path
                    outName = name;
                    if (name.endsWith(".class")) bytes = remapClass(bytes);
                }
                jos.putNextEntry(new JarEntry(outName));
                jos.write(bytes);
                jos.closeEntry();
            }
        }
    }

    /** Relocate {@code org/objectweb/asm} -> {@code mtn/internal/asm5/org/objectweb/asm} in a class
     *  file's constant pool. Returns a new byte[] when anything changed, the input array otherwise. */
    public static byte[] remapClass(byte[] input) {
        byte[] r = Renamer.remap(input, OLD, NEW);
        return r == null ? input : r;
    }

    private static byte[] readFully(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /** Constant-pool rewriter shared by the tool and (in its own source file) the runtime remap. */
    static final class Renamer {
        private Renamer() {}

        static byte[] remap(byte[] in, byte[] old, byte[] repl) {
            if (in.length < 10 || (in[0] != (byte) 0xCA || in[1] != (byte) 0xFE || in[2] != (byte) 0xBA || in[3] != (byte) 0xBE)) {
                return null; // not a class file
            }
            int cpCount = u16(in, 8);
            int off = 10;
            boolean changed = false;
            ByteArrayOutputStream cp = new ByteArrayOutputStream();
            // write magic+minor+major verbatim, then cpCount once, then per-entry
            cp.write(in, 0, 8);
            cp.write((cpCount >>> 8) & 0xFF);
            cp.write(cpCount & 0xFF);
            for (int i = 1; i < cpCount; i++) {
                int tag = in[off] & 0xFF;
                off++;
                switch (tag) {
                    case 1: { // Utf8
                        int len = u16(in, off);
                        off += 2;
                        byte[] u = new byte[len];
                        System.arraycopy(in, off, u, 0, len);
                        off += len;
                        byte[] nu = rewrite(u, old, repl);
                        if (nu != null) { u = nu; changed = true; }
                        cp.write(1);
                        cp.write((u.length >>> 8) & 0xFF);
                        cp.write(u.length & 0xFF);
                        cp.write(u, 0, u.length);
                        break;
                    }
                    case 3: case 4: // Integer, Float
                        cp.write(tag); cp.write(in, off, 4); off += 4; break;
                    case 5: case 6: // Long, Double (single entry, 2 cp slots)
                        cp.write(tag); cp.write(in, off, 8); off += 8; i++; break;
                    case 7: case 8: case 16: case 19: case 20: // Class, String, MethodType, Module, Package
                        cp.write(tag); cp.write(in, off, 2); off += 2; break;
                    case 15: // MethodHandle
                        cp.write(tag); cp.write(in, off, 3); off += 3; break;
                    case 9: case 10: case 11: case 12: case 17: case 18: // refs + NameAndType + (Invoke)Dynamic
                        cp.write(tag); cp.write(in, off, 4); off += 4; break;
                    default:
                        throw new IllegalStateException("unexpected constant pool tag " + tag + " at " + (off - 1));
                }
            }
            if (!changed) return null;
            cp.write(in, off, in.length - off); // remainder (access/flags/fields/methods/attrs) verbatim
            return cp.toByteArray();
        }

        /** Rewrite {@code old} -> {@code repl} at token boundaries. Returns null when unchanged. */
        static byte[] rewrite(byte[] s, byte[] old, byte[] repl) {
            if (s.length < old.length) return null;
            int matches = 0;
            for (int i = 0; i + old.length <= s.length; i++) {
                if (boundary(s, i, i + old.length) && startsWithAt(s, i, old)) {
                    matches++;
                    i += old.length - 1;
                }
            }
            if (matches == 0) return null;
            byte[] out = new byte[s.length + (repl.length - old.length) * matches];
            int oi = 0;
            for (int i = 0; i < s.length; ) {
                if (i + old.length <= s.length && boundary(s, i, i + old.length) && startsWithAt(s, i, old)) {
                    System.arraycopy(repl, 0, out, oi, repl.length);
                    oi += repl.length;
                    i += old.length;
                } else {
                    out[oi++] = s[i++];
                }
            }
            return out;
        }

        private static boolean boundary(byte[] s, int start, int end) {
            boolean prevOk = start == 0 || s[start - 1] == (byte) 'L';
            if (!prevOk) return false;
            if (end < s.length) {
                byte c = s[end];
                return c == (byte) '/' || c == (byte) ';';
            }
            return true;
        }

        private static boolean startsWithAt(byte[] s, int at, byte[] p) {
            for (int i = 0; i < p.length; i++) {
                if (s[at + i] != p[i]) return false;
            }
            return true;
        }

        private static int u16(byte[] b, int off) {
            return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
        }
    }
}
