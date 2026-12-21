package example.phantom.launch;

import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassVisitor;
import mtn.internal.asm5.org.objectweb.asm.ClassWriter;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;

/**
 * FORGE-003: the two MTN-PHANTOM-INTERCEPT-001 transforms, ported into the phantom class loader
 * (structure is law - phantom sources untouched; these patch class bytes at defineClass time).
 *
 * Both replacements are WIDTH-PRESERVING (3 bytes -> 3 bytes), so instruction offsets and any
 * StackMapTable stay valid; never jump/hook, never mutate the exception table. Compiled against
 * ASM 5.0.3 API (Opcodes.ASM5) so the bootstrap jar runs on the ASM 5.0.3 supplied to the
 * phantom URLs (also what FML 1.7.10's own RemappingClassAdapter-based transformers expect).
 */
public final class Transformers {

    private Transformers() {}

    /** (T-6.B) Neutralize java/lang/System.exit:(I)V - phantom Minecraft.run() finally calls
     *  System.exit(0) which (T-5.1) killed the ENTIRE shared JVM on phantom window close.
     *  Replaces the 3-byte INVOKESTATIC with {@code POP NOP NOP}: pops the int exit-code arg,
     *  returns void - stack-equivalent to the original call. Registered under prefix "mtn/" so it
     *  covers Minecraft (all 5 sites) and every phantom/forge class loaded afterwards. */
    public static byte[] nopSystemExit(byte[] source) {
        return transform(source, new MethodVisitorFactory() {
            public MethodVisitor wrap(MethodVisitor superMv) {
                return new MethodVisitor(Opcodes.ASM5, superMv) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "java/lang/System".equals(owner)
                                && "exit".equals(mname) && "(I)V".equals(mdesc)) {
                            super.visitInsn(Opcodes.POP);
                            super.visitInsn(Opcodes.NOP);
                            super.visitInsn(Opcodes.NOP);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, mname, mdesc, itf);
                    }
                };
            }
        });
    }

    /** (T-6.A) Hide the phantom window: LinuxDisplay.createWindow(...) ends with
     *  {@code INVOKESTATIC LinuxDisplay.mapRaised(JJ)V} - the ONLY mapping call in LWJGL 2.9.1
     *  (native XMapRaised). Replacing it with {@code POP2 POP2 NOP} pops the two long args and
     *  leaves the X window CREATED but NEVER MAPPED => not viewable, while GLX context, swap
     *  buffers and sound all keep working. Applied to the exact LinuxDisplay class at defineClass
     *  time (this loader routes org.lwjgl.* through its OWN findClass, so the transform runs). */
    public static byte[] hideMapRaised(byte[] source) {
        return transform(source, new MethodVisitorFactory() {
            public MethodVisitor wrap(MethodVisitor superMv) {
                return new MethodVisitor(Opcodes.ASM5, superMv) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mname, String mdesc, boolean itf) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "org/lwjgl/opengl/LinuxDisplay".equals(owner)
                                && "mapRaised".equals(mname) && "(JJ)V".equals(mdesc)) {
                            super.visitInsn(Opcodes.POP2);
                            super.visitInsn(Opcodes.POP2);
                            super.visitInsn(Opcodes.NOP);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, mname, mdesc, itf);
                    }
                };
            }
        });
    }

    // ---- plumbing: run a MethodVisitorFactory over every method, width-preserving ----
    private interface MethodVisitorFactory { MethodVisitor wrap(MethodVisitor superMv); }

    private static byte[] transform(byte[] source, MethodVisitorFactory f) {
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // no COMPUTE_MAXS/FRAMES (width-preserving)
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM5, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                    String signature, String[] exceptions) {
                return f.wrap(super.visitMethod(access, name, desc, signature, exceptions));
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
    }
}
