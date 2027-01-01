package example.phantom.launch;

import mtn.minecraft_layer.net.minecraft.launchwrapper.LaunchClassLoader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;

import mtn.core.ClassDumpSink;

/**
 * FORGE-003: the phantom 1.7.10 class loader, now a SUBCLASS of the RELOCATED launchwrapper
 * LaunchClassLoader (mtn.minecraft_layer.net.minecraft.launchwrapper.LaunchClassLoader).
 *
 * WHY: FML's bootstrap does {@code (LaunchClassLoader) loader} casts - Loader.<init>() ->
 * ModClassLoader.<init>() casts the classloader that defined the FML classes, and the
 * Launch/lw chain reads LaunchClassLoader API (getSources/addURL/registerTransformer/
 * getClassBytes). Being a LaunchClassLoader makes those casts/bindings succeed. This class lives
 * on the phantom URL set and is instantiated reflectively by PhantomBridge via a bootstrap
 * URLClassLoader over the same URL list (parent=PlatformCL), so Fabric classes remain invisible
 * here and phantom net.minecraft.* never leaks into the Fabric class loader.
 *
 * ISOLATION: super(urls) -> URLClassLoader(urls, null); nothing delegates to Fabric knot or to
 * PlatformClassLoader except the java., javax., sun. and jdk. prefixes, which findClass routes
 * explicitly.
 *
 * TRANSFORMS (kept, structure is law - phantom sources untouched):
 *  - System.exit(I)V -> POP NOP NOP for every mtn/* class (T-6.B intercept, width-preserving);
 *  - LinuxDisplay.mapRaised(JJ)V -> POP2 POP2 NOP for the exact org/lwjgl/opengl/LinuxDisplay
 *    (T-6.A, hidden window), and org/lwjgl.* / org.apache.logging.* are loaded from THIS loader's
 *    URLs (NOT the launchwrapper parent-delegated classLoaderExceptions) so that transform runs
 *    and LWJGL2/log4j resolve inside the phantom world;
     *  - mods-jar classes (phantom-mods URLs only) get namespace relocation + SRG->MCP remap
     *    (Relocator). Pre-remapped phantom/forge/launchwrapper classes are never re-remapped.
     *  - MTN-FABRIC-001: classes that still reference org/objectweb/asm (the 1.7.10 FML/forge
     *    payload, since ASM 5 was relocated to mtn/internal/asm5/...) get an idempotent
     *    constant-pool rewrite at defineClass time (Asm5Rename) - the transformer jar ships NO
     *    org/objectweb/asm classes, so this keeps FML's asm-using classes resolvable.
     *  - resource fallback: 1.7.10 top-level resources (assets/**, *.properties/*.cfg/*.xml keys)
     *    moved to mtn_payload/1.7.10/{assets,root}/ by the layer assembler are still served here.
 *
 * findClass is overridden wholesale (deliberately NOT the launchwrapper pipeline): full control
 * over routing+transforms, and FML's registered transformers (registerTransformer) still queue in
 * LaunchClassLoader's list for FML bookkeeping (ModClassLoader.addModAPITransformer) without
 * re-applying to already-relocated+deobf classes.
 */
public final class PhantomLaunchLoader extends LaunchClassLoader {

    private final boolean nopExit;
    private final boolean hideMap;
    private final URL[] modsJars;                       // jars whose classes get relocation+remap
    private final Relocator relocator;
    private final ClassDumpSink classDump;              // TESTS-REAL-001 PART A: dump exact
                                                        // transformed bytes at defineClass
                                                        // (mtn.core sink; coverage namespaces)
    private final boolean eventTransform;               // FORGE-007 gate (BREAK-proof switch):
                                                        // -Dphantom.eventTransform=false reproduces
                                                        // the stock broken Event behavior

    public PhantomLaunchLoader(URL[] urls, boolean nopExit, boolean hideMap, URL[] modsJars, String mcpCsvDir) {
        super(urls);
        this.nopExit = nopExit;
        this.hideMap = hideMap;
        this.modsJars = (modsJars == null) ? new URL[0] : modsJars;
        this.relocator = new Relocator(mcpCsvDir);
        // TURN-51: SRG->MCP members are resolved by validating the candidate name+descriptor against the
        // ACTUAL layer declarations (ASM over this loader's class bytes, no class-loading -> safe inside
        // the transform pass). A static source-priority is wrong (mcp908 says World field_72995_K=isClient
        // while stable_12 + the layer say isRemote).
        this.relocator.setLayerLookup(new Relocator.ClasspathLayer(this));
        this.classDump = new ClassDumpSink(System.getProperty("phantom.classDump", ""));
        this.eventTransform = !"false".equalsIgnoreCase(System.getProperty("phantom.eventTransform", "true"));
    }

    /** Mapping source used by the SRG->MCP remap (for the bridge log). */
    public String relocatorMappingSource() {
        return relocator.mappingSource();
    }

    @Override
    public Class<?> findClass(String name) throws ClassNotFoundException {
        String internal = name.replace('.', '/');
        // FORGE-005: serve the JDK21-safe ObjectHolderRef replacement VERBATIM (stock FML uses the
        // JDK8 sun.reflect.ReflectionFactory.newFieldAccessor hack, gone on JDK21 -> blows up in
        // Loader.preinitializeMods). The override bytes live in phantom-launch-loader.jar under
        // __phantom_override/<internal>.class (built by tools/phantom-launch/build.sh) and are
        // served BEFORE any URL-order / forge-jar copy, with no transform applied.
        if ("mtn/forge_layer/cpw/mods/fml/common/registry/ObjectHolderRef".equals(internal)) {
            URL ovr = findResource("__phantom_override/" + internal + ".class");
            if (ovr != null) {
                try {
                    try (InputStream in = ovr.openStream()) {
                        byte[] bytes = readFully(in);
                        classDump.write(internal, bytes);
                        ProtectionDomain pd = new ProtectionDomain(new CodeSource(ovr, (Certificate[]) null), null, this, null);
                        return defineClass(name, bytes, 0, bytes.length, pd);
                    }
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
            // no override staged -> fall through to normal loading (forge jar's original)
        }
        // SINGLE LaunchClassLoader IDENTITY: this class (PhantomLaunchLoader) is itself loaded by
        // the bootstrap URLClassLoader over the same URL set, and its supertype LaunchClassLoader
        // lives there. If the phantom loader (cl) defined its OWN mtn...LaunchClassLoader copy,
        // that copy would differ from the one PhantomLaunchLoader extends -> FML's
        // ModClassLoader.<init> `(LaunchClassLoader) loader` cast would still fail (observed in
        // the FORGE-003 first run). Route the whole launchwrapper package back to the bootstrap
        // loader so FML's Launch/LaunchClassLoader/ITweaker/IClassTransformer bind to the same
        // classes PhantomLaunchLoader is built upon.
        if (internal.startsWith("mtn/minecraft_layer/net/minecraft/launchwrapper/")) {
            return PhantomLaunchLoader.class.getClassLoader().loadClass(name);
        }
        // Platform/boot classes always to the platform loader (matches LaunchClassLoader's
        // classLoaderExceptions for java./javax., plus jdk./sun. for JDK21). src is compiled with
        // JDK8 (no ClassLoader.getPlatformClassLoader symbol) but runs on JDK21, where the system
        // class loader's parent IS the platform loader.
        if (internal.startsWith("java/") || internal.startsWith("javax/")
                || internal.startsWith("jdk/") || internal.startsWith("sun/")) {
            ClassLoader platform = ClassLoader.getSystemClassLoader();
            if (platform.getParent() != null) platform = platform.getParent();
            return platform.loadClass(name);
        }
        // Everything else loads from THIS loader's URL set (own resource only; parent never
        // consulted) so all transforms + isolation apply. No Fabric visibility possible.
        String path = internal + ".class";
        URL res = findResource(path);
        if (res == null) return super.findClass(name); // LaunchClassLoader's path (throws CNFE, uses its negative cache)
        byte[] bytes;
        try {
            try (InputStream in = res.openStream()) { bytes = readFully(in); }
        } catch (IOException e) {
            throw new ClassNotFoundException(name, e);
        }
        bytes = transform(internal, bytes, res);
        classDump.write(internal, bytes);
        // CodeSource = the resource URL => sealed lwjgl-2.9.1.jar (global Sealed:true) passes.
        ProtectionDomain pd = new ProtectionDomain(new CodeSource(res, (Certificate[]) null), null, this, null);
        return defineClass(name, bytes, 0, bytes.length, pd);
    }

    private byte[] transform(String internal, byte[] bytes, URL res) {
        if (nopExit && internal.startsWith("mtn/")) {
            bytes = Transformers.nopSystemExit(bytes);
        }
        if (hideMap && "org/lwjgl/opengl/LinuxDisplay".equals(internal)) {
            bytes = Transformers.hideMapRaised(bytes);
        }
        // MTN-FABRIC-001: keep org.objectweb.asm references (FML/forge payload) resolvable against
        // the relocated mtn/internal/asm5/... ASM 5 inside the transformer jar. Idempotent: the
        // transformer's own (relocated) classes and already-relocated names are untouched.
        bytes = Asm5Rename.remap(bytes);
        // FML-ISOLATE-001: FML discovery must only ever see the runtime mod jars, never the Fabric
        // libs / mcp libraries on the phantom URL set. Rewrite ModClassLoader.getParentSources to
        // filter its result through DiscoveryFilter (called by ModDiscoverer.findClasspathMods).
        if ("mtn/forge_layer/cpw/mods/fml/common/ModClassLoader".equals(internal)) {
            bytes = Transformers.parentSourcesFilter(bytes);
        }
        if (modsJars.length > 0 && fromModsJar(res)) {
            byte[][] out = new byte[1][];
            Relocator.Summary s = relocator.relocate(internal, bytes, out);
            bytes = out[0];
            String un = s.unmappedSrg.isEmpty() ? "" : " unmapped=" + s.unmappedSrg;
            System.out.println("[phantom-relocate] " + internal
                    + " fields=" + s.fieldRemaps + " methods=" + s.methodRemaps + un);
        }
        // FORGE-007: port FML 1.7.10's EventSubscriptionTransformer — must run AFTER the mods-jar
        // relocation+remap so annotation descriptors/superNames are the RELOCATED names. Stock
        // skips the base Event, the (relocated) vanilla classes and no-package classes.
        if (eventTransform
                && !"mtn/forge_layer/cpw/mods/fml/common/eventhandler/Event".equals(internal)
                && !internal.startsWith("mtn/minecraft_layer/")
                && !internal.startsWith("mtn/internal/asm5/")
                && internal.indexOf('/') != -1) {
            bytes = Transformers.eventSubscription(internal, bytes, this);
        }
        // GLOBAL FIX Phase 3: guarded call-counter instrumentation (dev/probe). Inert unless
        // -Dphantom.instrument=... is set; prepends entry probes to MOD/layer/lwjgl methods.
        bytes = PhantomInstrument.inject(internal, bytes);
        return bytes;
    }

    /** True when the resource lives inside one of the staged payload/mods/*.jar URLs. */
    private boolean fromModsJar(URL res) {
        String rstr = res.toString();
        for (URL mu : modsJars) {
            if (rstr.startsWith("jar:" + mu + "!/")) return true;
        }
        return false;
    }

    /** MTN-FABRIC-001: map 1.7.10 top-level resources moved to mtn_payload/1.7.10/{assets,root}/
     *  by the layer assembler back to their original resource names (vanilla DefaultResourcePack +
     *  FML lookups read assets/ and the top-level *.properties/*.cfg keys by classpath). */
    @Override
    public URL getResource(String name) {
        URL u = super.getResource(name);
        if (u != null) return u;
        String flat = (name != null && name.startsWith("/")) ? name.substring(1) : name;
        if (flat == null || flat.isEmpty()) return null;
        String alt = null;
        if (flat.startsWith("assets/")) {
            alt = "mtn_payload/1.7.10/" + flat;
        } else if (flat.indexOf('/') < 0) {
            alt = "mtn_payload/1.7.10/root/" + flat;
        }
        return (alt == null) ? null : super.findResource(alt);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        URL u = getResource(name);
        if (u == null) return null;
        try {
            URLConnection c = u.openConnection();
            c.setUseCaches(false);
            return c.getInputStream();
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readFully(InputStream in) throws IOException {
        ByteArrayOutputStream bout = new ByteArrayOutputStream();
        byte[] buf = new byte[0x2000];
        int n;
        while ((n = in.read(buf)) >= 0) {
            bout.write(buf, 0, n);
        }
        return bout.toByteArray();
    }
}
