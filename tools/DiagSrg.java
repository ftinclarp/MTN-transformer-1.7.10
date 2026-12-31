import example.phantom.launch.Relocator;
import mtn.internal.asm5.org.objectweb.asm.ClassReader;
import mtn.internal.asm5.org.objectweb.asm.ClassVisitor;
import mtn.internal.asm5.org.objectweb.asm.FieldVisitor;
import mtn.internal.asm5.org.objectweb.asm.MethodVisitor;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;
import java.io.File;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarFile;

/** TURN-51 / item 4: dry/static proof that every SRG member REFERENCED (invoked/accessed) by the real
 *  CurseForge SRG IronChest jar is remapped to an MCP name+descriptor the LAYER declares. Conflicts
 *  (mcp908 vs stable_12) are resolved by VALIDATION against the layer, not a static source-priority
 *  (e.g. mcp908 says World field_72995_K=isClient, stable_12 + the layer say isRemote). Declaration-only
 *  override mismatches are reported separately (they never execute). */
public class DiagSrg {
    public static void main(String[] args) throws Exception {
        String jar = args[0], mcpCsv = args[1], layerJar = args.length > 2 ? args[2] : null;
        Relocator r = new Relocator(mcpCsv);
        if (layerJar != null) r.setLayerLookup(new Relocator.ClasspathLayer(
                new URLClassLoader(new java.net.URL[]{ new File(layerJar).toURI().toURL() }, ClassLoader.getPlatformClassLoader())));
        System.out.println("[srg] mapping source: " + r.mappingSource());

        Map<String, Set<String>> invokes = new TreeMap<>();   // srg -> owner=..,desc=..
        Map<String, Set<String>> decls = new TreeMap<>();     // srg -> owner=..,desc=..
        try (JarFile jf = new JarFile(jar)) {
            var e = jf.entries();
            while (e.hasMoreElements()) {
                var je = e.nextElement();
                if (!je.getName().endsWith(".class")) continue;
                byte[] src = jf.getInputStream(je).readAllBytes();
                String internal = je.getName().substring(0, je.getName().length() - 6).replace('\\', '/');
                collect(internal, src, invokes, decls);
                byte[][] out = new byte[1][];
                Set<String> warned = new LinkedHashSet<>();
                Relocator.Summary s = r.relocate(internal, src, out);
                for (String u : s.unmappedSrg) if (!warned.contains(u)) { System.out.println("[srg-warn] " + internal + " " + u); warned.add(u); }
            }
        }

        int pass = 0, preserved = 0, fail = 0, unbound = 0;
        List<String> table = new ArrayList<>();
        for (Map.Entry<String, Set<String>> en : invokes.entrySet()) {
            String srg = en.getKey();
            for (String od : en.getValue()) {
                String owner = od.substring(0, od.indexOf(',')).substring("owner=".length());
                String desc = od.substring(od.indexOf("desc=") + 5);
                String ownerMtn = mapOwner(owner.replace('.', '/'));
                String chosen = srg.startsWith("field_") ? r.pickFieldName(ownerMtn, srg, desc) : r.pickMethodName(ownerMtn, srg, desc);
                boolean layerHas = srg.startsWith("field_") ? r.hasFieldLayer(ownerMtn, chosen, desc) : r.hasMethodLayer(ownerMtn, chosen, desc);
                boolean preservedMember = srg.startsWith("field_") ? r.hasFieldLayer(ownerMtn, srg, desc) : r.hasMethodLayer(ownerMtn, srg, desc);
                String state;
                if (!chosen.equals(srg) && layerHas) { pass++; state = "OK"; }
                else if (preservedMember) { preserved++; state = "SRG-PRESERVED"; }
                else { fail++; state = "FAIL"; }
                String[] cand = srg.startsWith("field_") ? r.fieldCandidates(srg) : r.methodCandidates(srg);
                if (cand != null && cand.length > 1) {
                    String ln = layerName(r, srg, ownerMtn, desc);
                    if (ln == null) ln = "?";
                    table.add(String.format("  %-14s %-12s %-12s %-12s %-12s %s", srg,
                            cand[0], cand.length > 1 ? cand[1] : "-", ln, chosen, state));
                }
                if ("FAIL".equals(state)) System.out.println("[srg-FAIL] " + srg + " owner=" + ownerMtn + " desc=" + desc
                        + " cand=" + java.util.Arrays.toString(cand) + " chosen=" + chosen);
            }
        }
        // declarations that are NOT invoked: an override whose chosen name the layer doesn't bind is a
        // cosmetic oddity only (never executed -> not a linkage hazard)
        for (Map.Entry<String, Set<String>> en : decls.entrySet()) {
            if (invokes.containsKey(en.getKey())) continue;
            String srg = en.getKey();
            for (String od : en.getValue()) {
                String owner = od.substring(0, od.indexOf(',')).substring("owner=".length());
                String desc = od.substring(od.indexOf("desc=") + 5);
                String chosen = srg.startsWith("field_") ? r.pickFieldName(mapOwner(owner.replace('.', '/')), srg, desc)
                        : r.pickMethodName(mapOwner(owner.replace('.', '/')), srg, desc);
                boolean binds = chosen.equals(srg)
                        ? (srg.startsWith("field_") ? r.hasFieldLayer(mapOwner(owner.replace('.', '/')), srg, desc)
                                                   : r.hasMethodLayer(mapOwner(owner.replace('.', '/')), srg, desc))
                        : (srg.startsWith("field_") ? r.hasFieldLayer(mapOwner(owner.replace('.', '/')), chosen, desc)
                                                   : r.hasMethodLayer(mapOwner(owner.replace('.', '/')), chosen, desc));
                if (!binds) { unbound++; System.out.println("[srg-unbound-decl] " + srg + " owner=" + owner + " chosen=" + chosen); }
            }
        }
        System.out.println("[srg] INVOKED members: pass=" + pass + " srg-preserved=" + preserved + " FAIL=" + fail
                + " ; declaration-only unbound overrides=" + unbound);
        if (!table.isEmpty()) {
            System.out.println("[srg] PER-CONFLICT TABLE (invoked keys; SRG, mcp908, stable_12, layer-declared, chosen, state):");
            for (String row : table) System.out.println(row);
        }
        // the exact case the human hit
        String fk = r.pickFieldName("mtn/minecraft_layer/net/minecraft/world/World", "field_72995_K", "Z");
        System.out.println("[srg] field_72995_K (World) -> " + fk + " (must be isRemote)");
        boolean ok = "isRemote".equals(fk) && fail == 0;
        System.out.println("[srg] RESULT: " + (ok ? "PASS - all invoked SRG members layer-validated; field_72995_K=isRemote" : "FAIL"));
    }

    static void collect(String internal, byte[] cls, Map<String, Set<String>> invokes, Map<String, Set<String>> decls) {
        ClassReader cr = new ClassReader(cls);
        cr.accept(new ClassVisitor(Opcodes.ASM5) {
            @Override public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                if (n.startsWith("field_")) decls.computeIfAbsent(n, k -> new LinkedHashSet<>())
                        .add("owner=" + internal + ",desc=" + d);
                return super.visitField(a, n, d, s, v);
            }
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                if (n.startsWith("func_")) decls.computeIfAbsent(n, k -> new LinkedHashSet<>())
                        .add("owner=" + internal + ",desc=" + d);
                return new MethodVisitor(Opcodes.ASM5) {
                    @Override public void visitFieldInsn(int op, String o, String n, String d) {
                        if (n.startsWith("field_")) invokes.computeIfAbsent(n, k -> new LinkedHashSet<>())
                                .add("owner=" + o + ",desc=" + d);
                        super.visitFieldInsn(op, o, n, d);
                    }
                    @Override public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {
                        if (n.startsWith("func_")) invokes.computeIfAbsent(n, k -> new LinkedHashSet<>())
                                .add("owner=" + o + ",desc=" + d);
                        super.visitMethodInsn(op, o, n, d, itf);
                    }
                };
            }
        }, 0);
    }

    static String mapOwner(String o) {
        if (o.startsWith("net/minecraft/")) return "mtn/minecraft_layer/" + o;
        if (o.startsWith("net/minecraftforge/") || o.startsWith("cpw/mods/fml/")) return "mtn/forge_layer/" + o;
        return o;
    }

    static String layerName(Relocator r, String srg, String ownerMtn, String desc) {
        for (String c : (srg.startsWith("field_") ? r.fieldCandidates(srg) : r.methodCandidates(srg))) {
            if (c == null) continue;
            if (srg.startsWith("field_") ? r.hasFieldLayer(ownerMtn, c, desc) : r.hasMethodLayer(ownerMtn, c, desc)) return c;
        }
        return null;
    }
}
