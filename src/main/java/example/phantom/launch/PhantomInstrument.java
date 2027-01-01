package example.phantom.launch;

import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassWriter;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GLOBAL FIX Phase 3 — guarded, load-time CALL-COUNTER instrumentation (dev/probe only).
 *
 * <p>When {@code -Dphantom.instrument="internalClsA:m1,m2;internalClsB:m3"} is set, an entry probe
 * {@code PhantomInstrument.hit("cls.method")} is prepended to every matched method of every class the
 * phantom loader defines (mods, the relocated layer, even lwjgl {@code GL11} which the mod calls).
 * Counters + the first caller sites are exposed for the 3.0 render-path probe and the 3.3/3.5 evidence.
 *
 * <p>Guarded: without the property this class is inert and {@code inject()} returns the input bytes
 * untouched — production (no flag) is byte-identical to before. Never used to CHANGE behaviour: the
 * probe is a read-only counter into a static map (a single {@code ldc + invokestatic}, no locals, no
 * stack-frame change, so entry-prepending is frame-safe with {@code ClassWriter(reader, 0)}).
 */
public final class PhantomInstrument {
    private static volatile Map<String, String[]> MATCH;   // internal cls -> method names
    private static final Map<String, long[]> COUNTS = new LinkedHashMap<>();      // site -> [count, firstMs]
    private static final Map<String, String> FIRST_CALLER = new HashMap<>();      // site -> caller
    private static volatile boolean TARGETING_SELF = false;

    private PhantomInstrument() { }

    private static void ensureMatch() {
        if (MATCH != null) return;
        Map<String, String[]> m = new LinkedHashMap<>();
        String spec = System.getProperty("phantom.instrument", "");
        if (!spec.isEmpty()) {
            for (String cls : spec.split(";")) {
                if (cls.isEmpty()) continue;
                int c = cls.indexOf(':');
                if (c < 0) continue;
                String[] methods = cls.substring(c + 1).split(",");
                m.put(cls.substring(0, c), methods);
            }
        }
        MATCH = m;
    }

    public static boolean active() {
        ensureMatch();
        return !MATCH.isEmpty();
    }

    /** Entry probe (injected bytecode target). Records a hit + the first caller for the site. */
    public static void hit(String site) {
        long[] c = COUNTS.computeIfAbsent(site, k -> new long[]{ 0L, System.currentTimeMillis() });
        c[0]++;
        if (FIRST_CALLER.get(site) == null) {
            try {
                StackTraceElement[] st = Thread.currentThread().getStackTrace();
                String caller = st.length > 3 ? st[3].getClassName() + "." + st[3].getMethodName() : "?";
                FIRST_CALLER.put(site, caller);
            } catch (Throwable ignore) { }
        }
    }

    public static long count(String site) {
        long[] c = COUNTS.get(site);
        return c == null ? 0L : c[0];
    }

    public static Map<String, Long> snapshot() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : COUNTS.entrySet()) out.put(e.getKey(), e.getValue()[0]);
        return out;
    }

    public static String firstCaller(String site) {
        String c = FIRST_CALLER.get(site);
        return c == null ? "" : c;
    }

    public static String summary() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, long[]> e : COUNTS.entrySet()) {
            sb.append("\n  ").append(e.getKey()).append(" = ").append(e.getValue()[0])
              .append("  (first caller: ").append(firstCaller(e.getKey())).append(')');
        }
        return sb.toString();
    }

    /** Inject entry probes into matched methods of {@code internal}. Returns input bytes when inactive. */
    public static byte[] inject(String internal, byte[] bytes) {
        if (!active() || bytes == null) return bytes;
        TARGETING_SELF = true;
        try {
            if (internal.equals("example/phantom/launch/PhantomInstrument")) return bytes;
            final String[] want = MATCH.get(internal);
            if (want == null || want.length == 0) return bytes;
            ClassReader cr = new ClassReader(bytes);
            ClassWriter cw = new ClassWriter(cr, 0);
            final String cls = internal;
            cr.accept(new mtn.internal.asm5.org.objectweb.asm.ClassVisitor(Opcodes.ASM5, cw) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(access, name, desc, sig, ex);
                    for (String wm : want) {
                        if (wm.equals(name)) {
                            String site = cls + ':' + name;
                            return new MethodVisitor(Opcodes.ASM5, mv) {
                                @Override
                                public void visitCode() {
                                    super.visitCode();
                                    super.visitLdcInsn(site);
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                            "example/phantom/launch/PhantomInstrument", "hit",
                                            "(Ljava/lang/String;)V", false);
                                }
                            };
                        }
                    }
                    return mv;
                }
            }, 0);
            return cw.toByteArray();
        } finally {
            TARGETING_SELF = false;
        }
    }
}
