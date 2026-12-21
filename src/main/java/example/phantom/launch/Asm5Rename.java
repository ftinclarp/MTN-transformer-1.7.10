package example.phantom.launch;

/**
 * MTN-FABRIC-001: runtime mirror of the ASM 5 relocation rule (see {@code mtn.tool.RelocateAsm}).
 * Rewrites {@code org/objectweb/asm} -> {@code mtn/internal/asm5/org/objectweb/asm} in the constant
 * pool of any class the phantom loader defines that still references the old namespace (the
 * org.objectweb.asm classes in the 1.7.10 FML/forge payload - ASMModParser/ASMEventHandler/
 * FMLRemappingAdapter/...). Pure bytecode, width-safe, idempotent: an already-relocated name
 * (preceded by '/') never matches the {start, 'L'} boundary, so the transformer's own classes
 * (which import {@code mtn.internal.asm5.org.objectweb.asm.*}) pass through unchanged.
 */
public final class Asm5Rename {

    private static final byte[] OLD = "org/objectweb/asm".getBytes();
    private static final byte[] NEW = "mtn/internal/asm5/org/objectweb/asm".getBytes();

    private Asm5Rename() {}

    /** Remap the class bytes; returns the SAME array when nothing changed (fast path). */
    public static byte[] remap(byte[] input) {
        byte[] r = transform(input);
        return r == null ? input : r;
    }

    private static byte[] transform(byte[] in) {
        if (in.length < 10
                || in[0] != (byte) 0xCA || in[1] != (byte) 0xFE
                || in[2] != (byte) 0xBA || in[3] != (byte) 0xBE) {
            return null;
        }
        int cpCount = u16(in, 8);
        int off = 10;
        boolean changed = false;
        java.io.ByteArrayOutputStream cp = new java.io.ByteArrayOutputStream();
        cp.write(in, 0, 8);
        cp.write((cpCount >>> 8) & 0xFF);
        cp.write(cpCount & 0xFF);
        for (int i = 1; i < cpCount; i++) {
            int tag = in[off] & 0xFF;
            off++;
            switch (tag) {
                case 1: {
                    int len = u16(in, off);
                    off += 2;
                    byte[] u = new byte[len];
                    System.arraycopy(in, off, u, 0, len);
                    off += len;
                    byte[] nu = rewrite(u);
                    if (nu != null) { u = nu; changed = true; }
                    cp.write(1);
                    cp.write((u.length >>> 8) & 0xFF);
                    cp.write(u.length & 0xFF);
                    cp.write(u, 0, u.length);
                    break;
                }
                case 3: case 4: cp.write(tag); cp.write(in, off, 4); off += 4; break;
                case 5: case 6: cp.write(tag); cp.write(in, off, 8); off += 8; i++; break;
                case 7: case 8: case 16: case 19: case 20: cp.write(tag); cp.write(in, off, 2); off += 2; break;
                case 15: cp.write(tag); cp.write(in, off, 3); off += 3; break;
                case 9: case 10: case 11: case 12: case 17: case 18: cp.write(tag); cp.write(in, off, 4); off += 4; break;
                default:
                    throw new IllegalStateException("unexpected constant pool tag " + tag);
            }
        }
        if (!changed) return null;
        cp.write(in, off, in.length - off);
        return cp.toByteArray();
    }

    private static byte[] rewrite(byte[] s) {
        if (s.length < OLD.length) return null;
        int matches = 0;
        for (int i = 0; i + OLD.length <= s.length; i++) {
            if (boundary(s, i, i + OLD.length) && startsWithAt(s, i, OLD)) {
                matches++;
                i += OLD.length - 1;
            }
        }
        if (matches == 0) return null;
        byte[] out = new byte[s.length + (NEW.length - OLD.length) * matches];
        int oi = 0;
        for (int i = 0; i < s.length; ) {
            if (i + OLD.length <= s.length && boundary(s, i, i + OLD.length) && startsWithAt(s, i, OLD)) {
                System.arraycopy(NEW, 0, out, oi, NEW.length);
                oi += NEW.length;
                i += OLD.length;
            } else {
                out[oi++] = s[i++];
            }
        }
        return out;
    }

    private static boolean boundary(byte[] s, int start, int end) {
        if (!(start == 0 || s[start - 1] == (byte) 'L')) return false;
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
