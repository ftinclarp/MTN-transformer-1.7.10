package example.phantom.launch;

import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassVisitor;
import mtn.internal.asm5.org.objectweb.asm.ClassWriter;
import mtn.internal.asm5.org.objectweb.asm.FieldVisitor;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;
import mtn.internal.asm5.org.objectweb.asm.commons.Remapper;
import mtn.internal.asm5.org.objectweb.asm.commons.RemappingClassAdapter;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.nio.file.Files;

/**
 * FORGE-003 + TURN-51: MOD-006/007 relocation + SRG->MCP member remap, ported into the phantom class
 * loader (used for classes physically loaded from the payload/mods/*.jar URLs only). Binds a
 * ForgeGradle-built mod (SRG names, net.minecraft.* references) to the RELOCATED phantom API
 * (mtn.minecraft_layer.net.minecraft.*) AND the MCP (deobfuscated) field/method names it provides.
 *
 * Two MCP sources can disagree on the MCP name of one SRG key (mcp908 vs ForgeGradle mcp_stable_12 name a
 * few differently — e.g. field_72995_K is "isClient" in mcp908 but "isRemote" in stable_12, and MTN's
 * layer declares isRemote). A static source-priority is therefore WRONG. TURN-51 resolves every SRG member
 * by VALIDATING each candidate name+descriptor against the ACTUAL layer declarations (a {@link LayerLookup}
 * over the phantom CL's class bytes). The configured MCP conf dir + the bundled /srgmcp resources both
 * contribute candidate names; the layer decides which is real. Generic, zero per-mod rules.
 *
 * Staging (remapJar, before the phantom CL exists) performs NAMESPACE relocation ONLY (SRG members stay
 * SRG); the per-class load-time relocate() then remaps SRG->MCP with the layer-validating lookup.
 *
 * Uses asm-commons RemappingClassAdapter (ASM 5.0.3 API - the same era FML 1.7.10 uses), so the
 * bootstrap jar runs on the ASM 5.0.3 supplied on the phantom URL set. Never touches instruction
 * bodies/frames (width-preserving); only mods-jar classes are gated here (URL filter in
 * PhantomLaunchLoader).
 */
public final class Relocator {

    /** Looks up whether a layer/mnt class declares a member (name + descriptor). ASM over the class
     *  bytes, never class-loading (safe inside the loader's transform pass). */
    public interface LayerLookup {
        boolean hasField(String owner, String name, String desc);
        boolean hasMethod(String owner, String name, String desc);
    }

    /** Per-class relocation summary (for the load log; no test harness). */
    public static final class Summary {
        public int fieldRemaps = 0;
        public int methodRemaps = 0;
        public int layerConfirmed = 0;        // TURN-51: chosen name was validated against the layer
        public final List<String> unmappedSrg = new ArrayList<String>(8);
    }

    private final Map<String, String[]> fieldCands = new HashMap<String, String[]>();
    private final Map<String, String[]> methodCands = new HashMap<String, String[]>();
    private String sourceDesc = "none";
    private LayerLookup layer = null;
    /** When true pick() records nothing and picks the FIRST non-null candidate immediately (DiagSrg uses
     *  this to collect per-conflict tables without layer); default path uses layer validation. */
    private boolean collectOnly = false;

    public Relocator(String mcpCsvDir) {
        loadMappings(mcpCsvDir);
    }

    public String mappingSource() { return sourceDesc; }

    public Relocator setLayerLookup(LayerLookup ll) { this.layer = ll; return this; }

    /** Candidate MCP names for an SRG field name (might contain nulls / length 0 when absent). */
    public String[] fieldCandidates(String srg) { return fieldCands.get(srg); }
    public String[] methodCandidates(String srg) { return methodCands.get(srg); }

    /** RUNTIME-001 / TURN-51: pre-relocate a whole mod jar (NAMESPACE RELOCATION ONLY — SRG members are
     *  deliberately LEFT AS SRG) so FML's DISCOVERY — which ASM-parses the RAW jar bytes and keys its
     *  ASMDataTable by the annotation class names it finds — sees the RELOCATED names and thus matches
     *  the phantom FML's relocated lookups (Mod/SidedProxy/EventHandler/...). Non-class entries copied
     *  verbatim. The resulting jar is staged on the phantom CL, where the per-class Relocator re-runs:
     *  namespace relocation is now a no-op and the SRG->MCP member remap runs there WITH the layer
     *  lookup available (a correct reobf remap cannot be decided before the layer's declared members are
     *  consultable). */
    public static void remapJar(File in, File out, String mcpCsvDir) throws IOException {
        Relocator r = new Relocator(mcpCsvDir);
        Files.deleteIfExists(out.toPath());
        try (JarFile jf = new JarFile(in); JarOutputStream jos = new JarOutputStream(new FileOutputStream(out))) {
            Enumeration<JarEntry> e = jf.entries();
            while (e.hasMoreElements()) {
                JarEntry je = e.nextElement();
                byte[] bytes = readFully(jf.getInputStream(je));
                JarEntry o = new JarEntry(je.getName());
                if (je.getName().endsWith(".class")) {
                    String internal = je.getName().substring(0, je.getName().length() - 6).replace('\\', '/');
                    byte[][] rb = { bytes };
                    r.relocate(internal, bytes, rb, false);   // namespace only; SRG stays for the layer pass
                    jos.putNextEntry(o);
                    jos.write(rb[0]);
                } else {
                    jos.putNextEntry(o);
                    jos.write(bytes);
                }
                jos.closeEntry();
            }
        }
    }

    private static byte[] readFully(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > -1) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /** Load-time: run relocation + SRG->MCP remap (with the layer-validating lookup, if set). */
    public Summary relocate(String internalName, byte[] source, byte[][] outBytes) {
        return relocate(internalName, source, outBytes, true);
    }

    /** @param srgToMcp false = namespace relocation only (staging). */
    public Summary relocate(final String internalName, final byte[] source, final byte[][] outBytes, final boolean srgToMcp) {
        final Summary s = new Summary();
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // width-preserving -> no COMPUTE_FRAMES
        Remapper r = new Remapper() {
            @Override
            public String map(String id) {
                return relocateInternal(id);
            }
            @Override
            public Object mapValue(Object value) {
                if (value instanceof String) {
                    String v = (String) value;
                    String m = map(v);
                    if (!m.equals(v)) return m;
                }
                return super.mapValue(value);
            }
            @Override
            public String mapFieldName(String owner, String name, String descriptor) {
                if (!srgToMcp || !name.startsWith("field_")) return name;
                return pick(owner, name, descriptor, fieldCands, s, true);
            }
            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
                if (!srgToMcp || !name.startsWith("func_")) return name;
                return pick(owner, name, descriptor, methodCands, s, false);
            }
        };
        cr.accept(new RemappingClassAdapter(cw, r), ClassReader.EXPAND_FRAMES);
        outBytes[0] = cw.toByteArray();
        return s;
    }

    /** Public entry for DiagSrg: resolve one SRG member name the same way the renamer does (same
     *  candidates + layer validation); returns the chosen name or the original if unresolved. */
    public String pickFieldName(String owner, String srg, String desc) { return pick(owner, srg, desc, fieldCands, new Summary(), true); }
    public String pickMethodName(String owner, String srg, String desc) { return pick(owner, srg, desc, methodCands, new Summary(), false); }

    /** Layer-declared queries (DiagSrg assertions); null owner-safe. */
    public boolean hasFieldLayer(String owner, String name, String desc) { return layer != null && layer.hasField(owner, name, desc); }
    public boolean hasMethodLayer(String owner, String name, String desc) { return layer != null && layer.hasMethod(owner, name, desc); }

    /** Namespace relocation for an INTERNAL class name (mirrors the Remapper.map used in relocate). */
    public static String relocateInternal(String id) {
        if (id.startsWith("net/minecraft/"))      return "mtn/minecraft_layer/" + id;
        if (id.startsWith("net/minecraftforge/")) return "mtn/forge_layer/" + id;
        if (id.startsWith("cpw/mods/fml/"))       return "mtn/forge_layer/" + id;
        if (id.startsWith("net.minecraft."))      return "mtn.minecraft_layer." + id;
        if (id.startsWith("net.minecraftforge.")) return "mtn.forge_layer." + id;
        if (id.startsWith("cpw.mods.fml."))       return "mtn.forge_layer." + id;
        return id;
    }

    private String pick(String owner, String name, String desc, Map<String, String[]> cands, Summary s, boolean isField) {
        String[] c = cands.get(name);
        if (c == null) { s.unmappedSrg.add((isField ? "F:" : "M:") + name); return name; }
        String[] ordered = ordered(c);
        if (ordered.length == 0) { s.unmappedSrg.add((isField ? "F:" : "M:") + name); return name; }
        // Only vanilla/mnt owners are layer-validated; a mod class's OWN SRG members keep the map priority.
        if (layer != null) {
            for (String cand : ordered) {
                boolean ok = isField ? layer.hasField(owner, cand, desc) : layer.hasMethod(owner, cand, desc);
                if (ok) {
                    if (cand.equals(name)) return name;
                    s.fieldRemaps += isField ? 1 : 0; s.methodRemaps += isField ? 0 : 1;
                    s.layerConfirmed++;
                    return cand;
                }
            }
            // none of the candidates is declared by the layer: keep the first (best effort) + record.
            // TURN-51: do NOT emit a bogus MCP name the layer cannot bind — leave the SRG name (honest
            // unmapped marker) so a declaration-only override stays inert and any real caller is visible
            // as unresolved in the log.
            s.unmappedSrg.add((isField ? "F:" : "M:") + name + " (no layer-declared candidate; left SRG)");
            return name;
        }
        // no layer lookup: source priority (first non-null candidate).
        if (ordered[0].equals(name)) return name;
        s.fieldRemaps += isField ? 1 : 0; s.methodRemaps += isField ? 0 : 1;
        return ordered[0];
    }

    /** non-null candidates, dedup, order preserved. */
    private static String[] ordered(String[] c) {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        for (String x : c) if (x != null && !x.isEmpty()) set.add(x);
        return set.toArray(new String[0]);
    }

    // ---- MCP conf csv loading into CANDIDATE lists ----
    // TURN-51: two sources (configured MCP conf dir, bundled srgmcp union) feed per-SRG candidate lists;
    // the layer lookup picks the real name. No static precedence on conflicts.
    private void loadMappings(String confDir) {
        StringBuilder sb = new StringBuilder();
        if (confDir != null && confDir.length() > 0 && new File(confDir, "fields.csv").isFile()) {
            int f = loadCsv(new File(confDir, "fields.csv"), fieldCands);
            int m = loadCsv(new File(confDir, "methods.csv"), methodCands);
            sb.append(confDir).append("(fields=").append(f).append(",methods=").append(m).append(')');
        }
        try (BufferedReader bf = resourceReader("/srgmcp/fields.csv");
             BufferedReader bm = resourceReader("/srgmcp/methods.csv")) {
            if (bf != null) loadCsvStream(bf, fieldCands);
            if (bm != null) loadCsvStream(bm, methodCands);
            if (bf != null || bm != null) sb.append(sb.length() > 0 ? "+" : "").append("bundled-srgmcp");
        } catch (IOException ignore) { }
        sourceDesc = sb.length() == 0 ? "none" : "candidates[" + sb.toString() + "]";
    }

    private static BufferedReader resourceReader(String path) {
        InputStream is = Relocator.class.getResourceAsStream(path);
        if (is == null) return null;
        return new BufferedReader(new java.io.InputStreamReader(is, java.nio.charset.StandardCharsets.UTF_8));
    }

    private void loadCsvStream(BufferedReader br, Map<String, String[]> out) throws IOException {
        parseCsv(br, out);
    }

    private static int loadCsv(File f, Map<String, String[]> out) {
        if (!f.isFile()) return 0;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            return parseCsv(br, out);
        } catch (IOException e) {
            throw new IllegalStateException("pLR: cannot read " + f, e);
        }
    }

    /** Appends every (searge,name) row as a candidate (dedup, order preserved) — a key may appear several
     *  times across sources, each contributing one candidate for the layer lookup to choose from. */
    private static int parseCsv(BufferedReader br, Map<String, String[]> out) throws IOException {
        int n = 0;
        String line;
        boolean first = true;
        while ((line = br.readLine()) != null) {
            if (line.isEmpty()) continue;
            if (first) { first = false; continue; } // header: searge,name,side,desc
            int c1 = line.indexOf(',');
            if (c1 < 0) continue;
            String searge = line.substring(0, c1);
            int c2 = line.indexOf(',', c1 + 1);
            if (c2 < 0) continue;
            String name = line.substring(c1 + 1, c2);
            if (searge.isEmpty() || name.isEmpty()) continue;
            if (!searge.startsWith("func_") && !searge.startsWith("field_")) continue;
            String[] prev = out.get(searge);
            if (prev == null) {
                out.put(searge, new String[] { name });
            } else {
                String[] next = new String[prev.length + 1];
                System.arraycopy(prev, 0, next, 0, prev.length);
                next[prev.length] = name;
                out.put(searge, next);
            }
            n++;
        }
        return n;
    }

    // ==========================================================================================
    // Layer member lookup (ASM over the provider classloader's class bytes, no class-loading).
    // ==========================================================================================

    /** ASM-over-bytes layer lookup. Vanilla SRG member names + descriptors are GLOBALLY unique in the
     *  MCP-named layer, so the lookup is a one-time lazy index of EVERY layer class's declared field /
     *  method (name+descriptor). The owner argument is kept for API symmetry but not used — this works for
     *  mod-class owners too (their overrides must match the layer's names; the resolver compares against
     *  the layer set directly). Safe inside the loader's transform pass (no class-loading). */
    public static final class ClasspathLayer implements LayerLookup {
        private final ClassLoader cl;
        private final Set<String> fields = new HashSet<String>();
        private final Set<String> methods = new HashSet<String>();
        private boolean indexed = false;
        private int scanned = 0;

        public ClasspathLayer(ClassLoader cl) { this.cl = cl; }

        public int scanned() { return scanned; }

        @Override
        public boolean hasField(String owner, String name, String desc) {
            ensureIndexed();
            return fields.contains(name + "\u0000" + mapDescriptor(desc));
        }

        @Override
        public boolean hasMethod(String owner, String name, String desc) {
            ensureIndexed();
            return methods.contains(name + "\u0000" + mapDescriptor(desc));
        }

        private synchronized void ensureIndexed() {
            if (indexed) return;
            indexed = true;
            try {
                if (cl instanceof java.net.URLClassLoader) {
                    for (java.net.URL u : ((java.net.URLClassLoader) cl).getURLs()) {
                        if (!u.getProtocol().equals("file")) continue;
                        File f = new File(u.toURI());
                        if (!f.isFile()) continue;
                        try (JarFile jf = new JarFile(f)) {
                            Enumeration<JarEntry> e = jf.entries();
                            while (e.hasMoreElements()) {
                                JarEntry je = e.nextElement();
                                if (!je.getName().endsWith(".class")
                                        || !je.getName().startsWith("mtn/")) continue;
                                byte[] bytes = jf.getInputStream(je).readAllBytes();
                                try {
                                    scanned++;
                                    ClassReader cr = new ClassReader(bytes);
                                    cr.accept(new ClassVisitor(Opcodes.ASM5) {
                                        @Override public FieldVisitor visitField(int acc, String n, String d, String sig, Object val) {
                                            fields.add(n + "\u0000" + d);
                                            return super.visitField(acc, n, d, sig, val);
                                        }
                                        @Override public MethodVisitor visitMethod(int acc, String n, String d, String sig, String[] ex) {
                                            methods.add(n + "\u0000" + d);
                                            return super.visitMethod(acc, n, d, sig, ex);
                                        }
                                    }, 0);
                                } catch (Throwable ignore) { }
                            }
                        }
                    }
                }
            } catch (Throwable t) { /* lookup degrades to empty */ }
        }

        private static byte[] readAll(InputStream in) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int x;
            while ((x = in.read(buf)) > -1) b.write(buf, 0, x);
            return b.toByteArray();
        }
    }

    /** Relocate type names inside a JVM descriptor (L net/... ;, arrays, method params) to the mtn
     *  namespace so a reference descriptor matches the layer-declared (relocated) descriptor. */
    public static String mapDescriptor(String d) {
        if (d == null) return null;
        StringBuilder sb = new StringBuilder(d.length() + 8);
        int i = 0;
        while (i < d.length()) {
            char c = d.charAt(i);
            if (c == 'L') {
                int semi = d.indexOf(';', i);
                if (semi < 0) { sb.append(d, i, d.length()); break; }
                sb.append('L').append(relocateInternal(d.substring(i + 1, semi))).append(';');
                i = semi + 1;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }
}
