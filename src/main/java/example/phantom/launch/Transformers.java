package example.phantom.launch;

import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassVisitor;
import mtn.internal.asm5.org.objectweb.asm.ClassWriter;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;
import mtn.internal.asm5.org.objectweb.asm.tree.AnnotationNode;
import mtn.internal.asm5.org.objectweb.asm.tree.ClassNode;
import mtn.internal.asm5.org.objectweb.asm.tree.FieldInsnNode;
import mtn.internal.asm5.org.objectweb.asm.tree.FieldNode;
import mtn.internal.asm5.org.objectweb.asm.tree.FrameNode;
import mtn.internal.asm5.org.objectweb.asm.tree.InsnNode;
import mtn.internal.asm5.org.objectweb.asm.tree.JumpInsnNode;
import mtn.internal.asm5.org.objectweb.asm.tree.LabelNode;
import mtn.internal.asm5.org.objectweb.asm.tree.MethodInsnNode;
import mtn.internal.asm5.org.objectweb.asm.tree.MethodNode;
import mtn.internal.asm5.org.objectweb.asm.tree.TypeInsnNode;
import mtn.internal.asm5.org.objectweb.asm.tree.VarInsnNode;

import java.util.List;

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

    /** FORGE-007: faithful port of FML 1.7.10's {@code EventSubscriptionTransformer} (stock
     *  source, relocated ASM 5.0.3 tree API). Real 1.7.10 runs this transformer on every class at
     *  load time to give Event subclasses their correct semantics:
     *   - a {@code @Cancelable} event gets an {@code isCancelable() { return true; }} override
     *     (this is what {@code Event.setCanceled(true)} checks BEFORE assigning, so
     *     {@code BlockEvent.BreakEvent.setCanceled(...)} no longer throws
     *     "Attempted to cancel a uncancelable event" — fixes the block-break server crash);
     *   - a {@code @HasResult} event gets an {@code hasResult() { return true; }} override;
     *   - an event without a no-arg ctor (WorldEvent*, EntityJoinWorldEvent, ConfigChangedEvent,
     *     PlayerLoggedInEvent, ...) gets one injected (chaining up to the superclass ctor), so
     *     {@code EventBus.register(Class,...)}'s {@code getConstructor()} succeeds instead of
     *     throwing {@code NoSuchMethodException} (fixes the ForgeModContainer.preInit spam);
     *   - each event gets a per-class {@code LISTENER_LIST} + {@code setup()}/{@code getListenerList()}
     *     plumbing so listener dispatch chains through the class hierarchy (ListenerList parent
     *     links), exactly like stock FML.
     *  The relocated constant-pool names (mtn/forge_layer/...) are used throughout; the class is
     *  parsed with {@code ClassNode} and re-emitted with {@code ClassWriter(cr, 0)} (original
     *  frames/maxs preserved for untouched methods; new methods carry explicit frames/maxs). */
    public static byte[] eventSubscription(String internal, byte[] bytes, ClassLoader loader) {
        try {
            ClassReader cr = new ClassReader(bytes);
            ClassNode cn = new ClassNode();
            cr.accept(cn, 0);
            if (buildEvents(cn, loader)) {
                ClassWriter cw = new ClassWriter(cr, 0); // preserve original frames/maxs
                cn.accept(cw);
                return cw.toByteArray();
            }
            return bytes;
        } catch (Throwable t) {
            return bytes; // stock transformer also swallows; never break class loading
        }
    }

    private static final String EVENT_CLASS =
            "mtn/forge_layer/cpw/mods/fml/common/eventhandler/Event";
    private static final String CANCELABLE_ANNO =
            "Lmtn/forge_layer/cpw/mods/fml/common/eventhandler/Cancelable;";
    private static final String HASRESULT_ANNO =
            "Lmtn/forge_layer/cpw/mods/fml/common/eventhandler/Event$HasResult;";
    private static final String LISTENER_LIST_TYPE =
            "mtn/forge_layer/cpw/mods/fml/common/eventhandler/ListenerList";
    private static final String LISTENER_LIST_DESC =
            "Lmtn/forge_layer/cpw/mods/fml/common/eventhandler/ListenerList;";

    private static boolean buildEvents(ClassNode cn, ClassLoader loader) throws Exception {
        Class<?> eventClass = loader.loadClass(EVENT_CLASS.replace('/', '.'));
        Class<?> parent = loader.loadClass(cn.superName.replace('/', '.'));
        if (!eventClass.isAssignableFrom(parent)) {
            return false;
        }
        String voidDesc = "()V";
        String boolDesc = "()Z";
        String listDescM = "()" + LISTENER_LIST_DESC;
        List<MethodNode> methods = cn.methods;
        boolean edited = false, hasSetup = false, hasGetListenerList = false, hasDefaultCtr = false,
                hasCancelable = false, hasResult = false;
        for (MethodNode m : methods) {
            if ("setup".equals(m.name) && voidDesc.equals(m.desc)
                    && (m.access & Opcodes.ACC_PROTECTED) == Opcodes.ACC_PROTECTED) {
                hasSetup = true;
            }
            if ((m.access & Opcodes.ACC_PUBLIC) == Opcodes.ACC_PUBLIC) {
                if ("getListenerList".equals(m.name) && listDescM.equals(m.desc)) hasGetListenerList = true;
                if ("isCancelable".equals(m.name) && boolDesc.equals(m.desc)) hasCancelable = true;
                if ("hasResult".equals(m.name) && boolDesc.equals(m.desc)) hasResult = true;
            }
            if ("<init>".equals(m.name) && voidDesc.equals(m.desc)) hasDefaultCtr = true;
        }
        if (cn.visibleAnnotations != null) {
            for (AnnotationNode an : cn.visibleAnnotations) {
                if (!hasResult && HASRESULT_ANNO.equals(an.desc)) {
                    MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, "hasResult", boolDesc, null, null);
                    m.instructions.add(new InsnNode(Opcodes.ICONST_1));
                    m.instructions.add(new InsnNode(Opcodes.IRETURN));
                    m.maxStack = 1; m.maxLocals = 1;
                    methods.add(m);
                    edited = true;
                } else if (!hasCancelable && CANCELABLE_ANNO.equals(an.desc)) {
                    MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC, "isCancelable", boolDesc, null, null);
                    m.instructions.add(new InsnNode(Opcodes.ICONST_1));
                    m.instructions.add(new InsnNode(Opcodes.IRETURN));
                    m.maxStack = 1; m.maxLocals = 1;
                    methods.add(m);
                    edited = true;
                }
            }
        }
        if (hasSetup) {
            if (!hasGetListenerList) {
                throw new RuntimeException("Event class defines setup() but does not define getListenerList! " + cn.name);
            }
            return edited;
        }
        String tSuper = cn.superName;
        cn.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
                "LISTENER_LIST", LISTENER_LIST_DESC, null, null));
        if (!hasDefaultCtr) {
            MethodNode ctor = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", voidDesc, null, null);
            ctor.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
            ctor.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, tSuper, "<init>", voidDesc, false));
            ctor.instructions.add(new InsnNode(Opcodes.RETURN));
            ctor.maxStack = 1; ctor.maxLocals = 1;
            methods.add(ctor);
        }
        MethodNode setup = new MethodNode(Opcodes.ACC_PROTECTED, "setup", voidDesc, null, null);
        setup.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        setup.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, tSuper, "setup", voidDesc, false));
        setup.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, "LISTENER_LIST", LISTENER_LIST_DESC));
        LabelNode once = new LabelNode();
        setup.instructions.add(new JumpInsnNode(Opcodes.IFNULL, once));
        setup.instructions.add(new InsnNode(Opcodes.RETURN));
        setup.instructions.add(once);
        setup.instructions.add(new FrameNode(Opcodes.F_SAME, 0, null, 0, null));
        setup.instructions.add(new TypeInsnNode(Opcodes.NEW, LISTENER_LIST_TYPE));
        setup.instructions.add(new InsnNode(Opcodes.DUP));
        setup.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        setup.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, tSuper, "getListenerList", listDescM, false));
        setup.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, LISTENER_LIST_TYPE,
                "<init>", "(" + LISTENER_LIST_DESC + ")V", false));
        setup.instructions.add(new FieldInsnNode(Opcodes.PUTSTATIC, cn.name, "LISTENER_LIST", LISTENER_LIST_DESC));
        setup.instructions.add(new InsnNode(Opcodes.RETURN));
        setup.maxStack = 3; setup.maxLocals = 1;
        methods.add(setup);
        MethodNode getter = new MethodNode(Opcodes.ACC_PUBLIC, "getListenerList", listDescM, null, null);
        getter.instructions.add(new FieldInsnNode(Opcodes.GETSTATIC, cn.name, "LISTENER_LIST", LISTENER_LIST_DESC));
        getter.instructions.add(new InsnNode(Opcodes.ARETURN));
        getter.maxStack = 1; getter.maxLocals = 1;
        methods.add(getter);
        return true;
    }

    /** FML-ISOLATE-001: keep {@code ModClassLoader.getParentSources()} as the discovery input but
     *  route its {@code File[]} through {@link DiscoveryFilter#sourcesBeforeFml}. Without this,
     *  FML 1.7.10's {@code ModDiscoverer.findClasspathMods} scans EVERY file on the phantom URL set
     *  (the mtn-layer/transformer/fake-api Fabric libs + all 1.7.10 mcp libs + the vanilla
     *  1.7.10.jar) as a mod-candidate source; only the staged runtime mods (relocated under the
     *  phantom gamedir) must ever be discovered as 1.7.10 mods. Inserted just before the method's
     *  {@code areturn} as {@code DUP / filter() / SWAP / POP / ARETURN} — the filter consumes the
     *  duplicated array and the original is discarded; maxStack is bumped to at least 2. This
     *  touches no existing bytecode offsets (the areturn is terminal) so frames stay valid. */
    public static byte[] parentSourcesFilter(byte[] source) {
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // width-preserving
        ClassVisitor cv = new ClassVisitor(Opcodes.ASM5, cw) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc,
                    String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, desc, signature, exceptions);
                if ("getParentSources".equals(name) && "()[Ljava/io/File;".equals(desc)) {
                    return new MethodVisitor(Opcodes.ASM5, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                // stack: [File[]] -> return DiscoveryFilter.sourcesBeforeFml(file[])
                                super.visitInsn(Opcodes.DUP);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                        "example/phantom/launch/DiscoveryFilter",
                                        "sourcesBeforeFml", "([Ljava/io/File;)[Ljava/io/File;", false);
                                super.visitInsn(Opcodes.SWAP);
                                super.visitInsn(Opcodes.POP);
                                super.visitInsn(Opcodes.ARETURN);
                                return;
                            }
                            super.visitInsn(opcode);
                        }
                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            super.visitMaxs(Math.max(maxStack, 2), maxLocals);
                        }
                    };
                }
                return mv;
            }
        };
        cr.accept(cv, 0);
        return cw.toByteArray();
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
