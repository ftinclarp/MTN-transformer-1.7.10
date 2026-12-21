package example.phantom.launch;

import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassWriter;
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
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.nio.file.Files;

/**
 * FORGE-003: MOD-006/007 relocation + SRG->MCP member remap, ported into the phantom class
 * loader (used for classes physically loaded from the payload/mods/*.jar URLs only). Binds a
 * ForgeGradle-built mod (SRG names, net.minecraft.* references) to the RELOCATED phantom API
 * (mtn.minecraft_layer.net.minecraft.*) AND the MCP (deobfuscated) field/method names it
 * provides. Maps loaded from the MCP conf dir fields.csv + methods.csv (side 0 = client wins).
 *
 * Uses asm-commons RemappingClassAdapter (ASM 5.0.3 API - the same era FML 1.7.10 uses), so the
 * bootstrap jar runs on the ASM 5.0.3 supplied on the phantom URL set. Never touches instruction
 * bodies/frames (width-preserving); only mods-jar classes are gated here (URL filter in
 * PhantomLaunchLoader); phantom/forge/launchwrapper/JDK/LWJGL classes are skipped by the caller.
 */
public final class Relocator {

    /** Per-class relocation summary (for the load log; no test harness). */
    public static final class Summary {
        public int fieldRemaps = 0;
        public int methodRemaps = 0;
        public final List<String> unmappedSrg = new ArrayList<String>(8);
    }

    private final Map<String, String> fieldMap = new HashMap<String, String>();
    private final Map<String, String> methodMap = new HashMap<String, String>();
    private String sourceDesc = "none";

    public Relocator(String mcpCsvDir) {
        loadMappings(mcpCsvDir);
    }

    public String mappingSource() { return sourceDesc; }

    /** RUNTIME-001: pre-relocate a whole mod jar (namespace cpw.mods.fml.. -> mtn.forge_layer..,
     *  net.minecraft* -> mtn.*, + SRG->MCP member remap) so FML's DISCOVERY — which ASM-parses the
     *  RAW jar bytes and keys its ASMDataTable by the annotation class names it finds — sees the
     *  RELOCATED names and thus matches the phantom FML's relocated lookups (Mod/SidedProxy/
     *  EventHandler/...). Non-class entries copied verbatim; class entries keep their internal
     *  names (relocation only rewrites references). The resulting jar is staged on the phantom CL,
     *  where the per-class Relocator re-runs idempotently (already-relocated names are no-ops). */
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
                    r.relocate(internal, bytes, rb);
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

    /** Run relocation + SRG->MCP remap; returns bytes via outBytes[0] + summary (never null). */
    public Summary relocate(String internalName, byte[] source, byte[][] outBytes) {
        Summary s = new Summary();
        ClassReader cr = new ClassReader(source);
        ClassWriter cw = new ClassWriter(cr, 0); // width-preserving -> no COMPUTE_FRAMES
        Remapper r = new Remapper() {
            @Override
            public String map(String id) {
                if (id.startsWith("net/minecraft/"))      return "mtn/minecraft_layer/" + id;
                if (id.startsWith("net/minecraftforge/")) return "mtn/forge_layer/" + id;
                if (id.startsWith("cpw/mods/fml/"))       return "mtn/forge_layer/" + id;
                if (id.startsWith("net.minecraft."))      return "mtn.minecraft_layer." + id;
                if (id.startsWith("net.minecraftforge.")) return "mtn.forge_layer." + id;
                if (id.startsWith("cpw.mods.fml."))       return "mtn.forge_layer." + id;
                return id;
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
                if (name.startsWith("field_")) {
                    String mcp = fieldMap.get(name);
                    if (mcp != null) { s.fieldRemaps++; return mcp; }
                    s.unmappedSrg.add("F:" + name);
                }
                return name;
            }
            @Override
            public String mapMethodName(String owner, String name, String descriptor) {
                if (name.startsWith("func_")) {
                    String mcp = methodMap.get(name);
                    if (mcp != null) { s.methodRemaps++; return mcp; }
                    s.unmappedSrg.add("M:" + name);
                }
                return name;
            }
        };
        cr.accept(new RemappingClassAdapter(cw, r), ClassReader.EXPAND_FRAMES);
        outBytes[0] = cw.toByteArray();
        return s;
    }

    // ---- MCP conf csv loading (searge,name,side,desc) ----
    private void loadMappings(String confDir) {
        File fields = new File(confDir, "fields.csv");
        File methods = new File(confDir, "methods.csv");
        int f = loadCsv(fields, fieldMap);
        int m = loadCsv(methods, methodMap);
        sourceDesc = confDir + " (fields.csv=" + f + ", methods.csv=" + m + ")";
    }

    /** Parses "searge,name,side,desc" with possible commas inside quoted desc; side 0 wins. */
    private static int loadCsv(File f, Map<String, String> out) {
        int n = 0;
        if (!f.isFile()) return 0;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (first) { first = false; continue; } // header: searge,name,side,desc
                String searge, name = null, side = null;
                int c1 = line.indexOf(',');
                if (c1 < 0) continue;
                searge = line.substring(0, c1);
                int c2 = line.indexOf(',', c1 + 1);
                if (c2 < 0) continue;
                name = line.substring(c1 + 1, c2);
                int c3 = line.indexOf(',', c2 + 1);
                side = c3 < 0 ? "" : line.substring(c2 + 1, c3);
                if (searge.isEmpty() || name.isEmpty()) continue;
                // side 0 (client) wins; otherwise keep first
                if ("0".equals(side)) out.put(searge, name);
                else out.putIfAbsent(searge, name);
                n++;
            }
        } catch (IOException e) {
            throw new IllegalStateException("pLR: cannot read " + f, e);
        }
        return n;
    }
}
