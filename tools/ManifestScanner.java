import example.phantom.launch.Relocator;
import mtn.internal.asm5.org.objectweb.asm.tree.*;
import mtn.internal.asm5.org.objectweb.asm.Opcodes;
import mtn.internal.asm5.org.objectweb.asm.ClassReader;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * GLOBAL FIX Phase 2 — MTN-mod-manifest scanner (WIRING ONLY, never behaviour).
 *
 * <p>Reads a 1.7.10 SRG mod jar (ASM tree, no loading, no execution) and emits the boundary-facts the
 * host needs to wire the mod's client API through the layer:
 * TESR bindings + per-tier texture ResourceLocations, GuiContainer class + xSize/ySize + background
 * textures, Container + slot coordinates (Slot x/y constants), block icon registration names
 * (registerIcons), getSubItems, getRenderType, and the openGui (IGuiHandler) -> Gui/Container wiring.
 * SRG member names are mapped to MCP via the same candidate mechanism as DiagSrg. NOTHING here
 * recognises a specific mod: the patterns are generic vanilla API shapes.
 *
 * Usage: ManifestScanner <srg-jar> <mcpCsv-or-> <classpath-jars...> <output.json>
 */
public class ManifestScanner {
    static Relocator R;

    // ---- shared pools -----------------------------------------------------------------------------
    static final Map<String, ClassMeta> META = new LinkedHashMap<>();          // internal name -> meta

    static final class ClassMeta {
        String name;
        String superName;
        List<String> bases = new ArrayList<>();      // full superclass chain (raw names)
        ClassNode node;
        boolean isVanilla() { return name.startsWith("mtn.") || name.startsWith("net/") || name.startsWith("cpw/mods/fml/") || name.startsWith("com/") || name.startsWith("org/"); }
    }

    public static void main(String[] args) throws Exception {
        String jarPath = args[0];
        String mcpCsv = args[1];
        String out = args[args.length - 1];
        R = new Relocator(mcpCsv);
        List<String> classpathJars = new ArrayList<>();
        for (int i = 2; i < args.length - 1; i++) classpathJars.add(args[i]);

        Map<String, byte[]> all = new LinkedHashMap<>();
        for (String jp : classpathJars) {
            try (JarFile j = new JarFile(jp)) {
                Enumeration<JarEntry> e = j.entries();
                while (e.hasMoreElements()) { JarEntry je = e.nextElement(); if (je.getName().endsWith(".class")) all.put(je.getName(), j.getInputStream(je).readAllBytes()); }
            }
        }
        Map<String, byte[]> modClasses = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : all.entrySet()) {
            String n = e.getKey().substring(0, e.getKey().length() - 6);
            if (n.startsWith("mtn/") || n.startsWith("net/minecraft") || n.startsWith("net/minecraftforge/")
                    || n.startsWith("cpw/mods/fml/") || n.startsWith("com/") || n.startsWith("org/") || n.startsWith("io/netty/") || n.startsWith("javax/")) continue;
            modClasses.put(n, e.getValue());
        }
        // read superclass chains (may span vanilla too)
        for (Map.Entry<String, byte[]> e : all.entrySet()) {
            String n = e.getKey().substring(0, e.getKey().length() - 6);
            ClassNode cn = new ClassNode();
            new ClassReader(e.getValue()).accept(cn, 0);
            ClassMeta m = new ClassMeta();
            m.name = n; m.node = cn; m.superName = cn.superName;
            META.put(n, m);
            m.bases.add(cn.name);
            String s = cn.superName;
            int guard = 0;
            while (s != null && guard++ < 30) {
                m.bases.add(s);
                byte[] sb = all.get(s + ".class");
                if (sb == null && s.startsWith("net/minecraft/")) sb = all.get("mtn/minecraft_layer/" + s + ".class");
                else if (sb == null && s.startsWith("net/minecraftforge/")) sb = all.get("mtn/forge_layer/" + s + ".class");
                if (sb == null) break;
                s = new ClassReader(sb).getSuperName();
            }
        }

        // ---- extract per-category wiring facts (generic patterns) ---------------------------------
        List<Map<String, Object>> blocks = new ArrayList<>();
        List<Map<String, Object>> tesrs = new ArrayList<>();
        List<Map<String, Object>> guis = new ArrayList<>();
        List<Map<String, Object>> containers = new ArrayList<>();
        List<String> teClasses = new ArrayList<>();
        List<Map<String, Object>> handlers = new ArrayList<>();
        Set<String> allTextures = new LinkedHashSet<>();
        Map<String, List<String>> tesrTeBind = new LinkedHashMap<>();   // TESR cls -> TE cls list
        Map<String, List<String>> blockTeByMeta = new LinkedHashMap<>();// block cls -> "meta:te"
        String itemRenderHelper = null;

        // pass 0: TESR<->TE + block<->TE bindings + textures from ANY mod class bytecode
        for (Map.Entry<String, byte[]> e : modClasses.entrySet()) {
            ClassNode cn = new ClassNode();
            try { new ClassReader(e.getValue()).accept(cn, 0); } catch (Throwable t) { continue; }
            scanTesrBindings(cn, META, tesrTeBind);
            scanBlockTes(cn, blockTeByMeta);
            List<String> tx = new ArrayList<>();
            scanTextures(cn, tx);
            allTextures.addAll(tx);
        }

        for (Map.Entry<String, byte[]> e : modClasses.entrySet()) {
            String name = e.getKey();
            ClassNode cn = new ClassNode();
            try { new ClassReader(e.getValue()).accept(cn, 0); } catch (Throwable t) { continue; }
            List<String> bases = META.get(name).bases;
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("cls", name.replace('/', '.'));
            List<String> textures = new ArrayList<>();
            scanTextures(cn, textures);
            if (!textures.isEmpty()) rec.put("textures", textures);

            boolean isTesr = hasBase(bases, "net/minecraft/client/renderer/tileentity/TileEntitySpecialRenderer");
            boolean isGui = hasBase(bases, "net/minecraft/client/gui/inventory/GuiContainer");
            boolean isContainer = hasBase(bases, "net/minecraft/inventory/Container");
            boolean isTileEntity = hasBase(bases, "net/minecraft/tileentity/TileEntity");
            boolean isBlock = hasBase(bases, "net/minecraft/block/Block");
            boolean isTeChestHelper = hasBase(bases, "net/minecraft/client/renderer/tileentity/TileEntityRendererChestHelper");

            if (isTeChestHelper) itemRenderHelper = name.replace('/', '.');
            if (isTesr) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("cls", name.replace('/', '.'));
                t.put("renderers", scanRendererMethods(cn));
                if (!textures.isEmpty()) t.put("textures", textures);
                // deterministic TESR<->TE binding: the FIRST parameter of the TESR's own render method
                // IS the rendered TileEntity subclass (func_147500_a's param is the generic base -> skip).
                List<String> binds = new ArrayList<>(tesrTeBind.getOrDefault(name, new ArrayList<>()));
                for (MethodNode mn : cn.methods) {
                    String d = mn.desc;
                    if (mn.name.equals("render") && d.length() > 3 && !d.startsWith("(Lnet/minecraft/tileentity")) {
                        String p0 = d.substring(1, d.indexOf(')')).split(";", 2)[0];
                        if (p0.startsWith("Lcpw/") || p0.startsWith("Lmtn/")) {
                            String te = p0.substring(1).replace('/', '.');
                            if (!binds.contains(te)) binds.add(te);
                        }
                    }
                }
                t.put("binds", binds);
                tesrs.add(t);
            }
            if (isGui) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("cls", name.replace('/', '.'));
                g.put("super", bases.get(1).replace('/', '.'));
                g.put("sizes", scanGuiSizes(cn));
                g.put("backgroundMethod", methodMcp(name, "func_146976_a", null));
                if (!textures.isEmpty()) g.put("textures", textures);
                guis.add(g);
            }
            if (isContainer) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("cls", name.replace('/', '.'));
                c.put("slotCoords", scanSlotCoords(cn));
                c.put("transferStack(mcp)", methodMcp(name, "func_82846_b", null));
                c.put("onContainerClosed(mcp)", methodMcp(name, "func_75134_a", null));
                containers.add(c);
            }
            if (isBlock) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("cls", name.replace('/', '.'));
                b.put("renderType", scanRenderType(cn));
                b.put("registerIcons", scanRegisterIcons(cn));
                b.put("getSubBlocks(mcp)", methodMcp(name, "func_149666_a", null));
                List<String> teByMeta = blockTeByMeta.getOrDefault(name, new ArrayList<>());
                b.put("tileEntities", teByMeta);
                if (!textures.isEmpty()) b.put("textures", textures);
                blocks.add(b);
            }
            if (isTileEntity) {
                teClasses.add(name.replace('/', '.'));
            }
            // IGuiHandler implementations (openGui wiring)
            boolean isIgui = false;
            for (String its : cn.interfaces) if (its.replace('/', '.').endsWith("IGuiHandler")) isIgui = true;
            if (isIgui) {
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("cls", name.replace('/', '.'));
                h.put("serverReturns", returnTypeOf(cn, "getServerGuiElement", all));
                h.put("clientReturns", returnTypeOf(cn, "getClientGuiElement", all));
                handlers.add(h);
            }
        }

        // ---- emit manifest ------------------------------------------------------------------------
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"scanner\": \"ManifestScanner (GLOBAL FIX Phase 2, wiring-only)\",\n");
        sb.append("  \"jar\": ").append(json(jarPath)).append(",\n");
        sb.append("  \"mods\": [\n    {\n");
        sb.append("      \"blocks\": ").append(jsonArr(blocks)).append(",\n");
        sb.append("      \"tesr\": ").append(jsonArr(tesrs)).append(",\n");
        sb.append("      \"guis\": ").append(jsonArr(guis)).append(",\n");
        sb.append("      \"containers\": ").append(jsonArr(containers)).append(",\n");
        sb.append("      \"tileEntities\": ").append(jsonArrStr(teClasses)).append(",\n");
        sb.append("      \"guiHandlers\": ").append(jsonArr(handlers)).append(",\n");
        sb.append("      \"itemRenderHelper\": ").append(json(itemRenderHelper == null ? "" : itemRenderHelper)).append(",\n");
        sb.append("      \"textures\": ").append(jsonArrStr(allTextures)).append("\n");
        sb.append("    }\n  ]\n}\n");
        Files.write(new File(out).toPath(), sb.toString().getBytes());
        System.out.println("[manifest] wrote " + out + " (" + sb.length() + " bytes)");
        System.out.println("[manifest] blocks=" + blocks.size() + " tesr=" + tesrs.size() + " guis=" + guis.size()
                + " containers=" + containers.size() + " te=" + teClasses.size() + " handlers=" + handlers.size()
                + " textures=" + allTextures.size());
        System.out.println("[manifest] renderType=" + (!blocks.isEmpty() ? blocks.get(0).get("renderType") : "n/a"));
    }

    static boolean hasBase(List<String> bases, String rawBase) {
        for (String b : bases) {
            String n = b.startsWith("mtn/minecraft_layer/") ? b.substring("mtn/minecraft_layer/".length())
                    : b.startsWith("mtn/forge_layer/") ? b.substring("mtn/forge_layer/".length()) : b;
            if (n.equals(rawBase)) return true;
        }
        return false;
    }

    /** Binding scan: TESR<->TE captured from ClientRegistry.bindTileEntitySpecialRenderer / the static
     *  TileEntityRendererDispatcher.mapSpecialRenderers map writes anywhere in the mod (clinit/client
     *  proxy). Also records block->TE wiring (createTileEntity NEW sites). */
    static void scanTesrBindings(ClassNode cn, Map<String, ClassMeta> meta, Map<String, List<String>> tesrTeBind) {
        for (MethodNode mn : cn.methods) {
            AbstractInsnNode[] ins = mn.instructions.toArray();
            for (int i = 0; i < ins.length; i++) {
                AbstractInsnNode in = ins[i];
                if (!(in instanceof MethodInsnNode min)) continue;
                boolean isBind = min.name.equals("bindTileEntitySpecialRenderer") && min.owner.endsWith("ClientRegistry");
                boolean isMapPut = min.name.equals("put") && min.owner.endsWith("TileEntityRendererDispatcher");
                if (!isBind && !isMapPut) continue;
                String renderer = null;
                String te = null;
                for (int j = i - 1; j >= 0 && j > i - 18; j--) {
                    AbstractInsnNode p = ins[j];
                    if (p instanceof TypeInsnNode tin && tin.getOpcode() == Opcodes.NEW && !tin.desc.startsWith("net/")) { if (renderer == null) renderer = tin.desc; }
                    else if (p instanceof LdcInsnNode l && l.cst instanceof mtn.internal.asm5.org.objectweb.asm.Type t && t.getSort() == 10) { if (te == null) te = t.getInternalName().replace('/', '.'); }
                    else if (p instanceof LdcInsnNode l && l.cst instanceof String s && (s.contains("/") || s.startsWith("L")) && !s.endsWith(".png") && !s.contains(":")) { if (te == null) te = s.startsWith("L") ? s.substring(1, s.length() - 1).replace('/', '.') : s.replace('/', '.'); }
                    else if (p instanceof MethodInsnNode x && x.getOpcode() == Opcodes.INVOKEVIRTUAL && x.owner.endsWith("Renderer") && (x.name.contains("render") || x.name.startsWith("get"))) break;
                    if (renderer != null && te != null) break;
                }
                if (renderer != null && te != null) {
                    tesrTeBind.computeIfAbsent(renderer, k -> new ArrayList<>());
                    if (!tesrTeBind.get(renderer).contains(te)) tesrTeBind.get(renderer).add(te);
                }
            }
        }
    }

    // ---- per-pattern extractors -------------------------------------------------------------------
    static List<String> scanRendererMethods(ClassNode cn) {
        List<String> out = new ArrayList<>();
        for (MethodNode mn : cn.methods) {
            String in = mn.name + mn.desc;
            if (in.contains("func_147500_a") || in.contains("renderTileEntityAt") || in.contains("render(")) {
                out.add("{srg='" + mn.name + "' desc='" + mn.desc + "' mcp='" + methodMcp(cn.name, mn.name, mn.desc) + "'}");
            }
        }
        return out;
    }

    static List<Integer> scanGuiSizes(ClassNode cn) {
        List<Integer> out = new ArrayList<>();
        for (MethodNode mn : cn.methods) {
            if (!mn.name.equals("<init>")) continue;
            for (AbstractInsnNode in : mn.instructions.toArray()) {
                if (in instanceof IntInsnNode iin) out.add(iin.operand);
                else if (in instanceof LdcInsnNode lin && lin.cst instanceof Integer) out.add((Integer) lin.cst);
                else if (in instanceof FieldInsnNode fin && (fin.name.equals("xSize") || fin.name.equals("ySize"))) {
                    out.add(-999); // symbolic: xSize/ySize referenced
                }
            }
            if (out.size() > 6) break;
        }
        return out;
    }

    static List<Integer> scanSlotCoords(ClassNode cn) {
        List<Integer> out = new ArrayList<>();
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals("<init>") && mn.desc.contains("IInventory")) {
                for (int i = 0; i < mn.instructions.size(); i++) {
                    AbstractInsnNode in = mn.instructions.get(i);
                    if (in instanceof MethodInsnNode min && (min.name.equals("addSlotToContainer") || min.owner.endsWith("Container") && min.name.equals("<init>"))) {
                        int start = i - 3 < 0 ? 0 : i - 3;
                        for (int j = start; j < i; j++) {
                            AbstractInsnNode p = mn.instructions.get(j);
                            if (p instanceof IntInsnNode iin) out.add(iin.operand);
                            else if (p instanceof LdcInsnNode lin && lin.cst instanceof Integer) out.add((Integer) lin.cst);
                        }
                    }
                }
            }
        }
        return out;
    }

    static Integer scanRenderType(ClassNode cn) {
        for (MethodNode mn : cn.methods) {
            if (!mn.name.startsWith("func_149645_b")) continue; // getRenderType
            for (AbstractInsnNode in : mn.instructions.toArray()) {
                if (in instanceof IntInsnNode iin) return iin.operand;
                if (in instanceof LdcInsnNode lin && lin.cst instanceof Integer) return (Integer) lin.cst;
                if (in instanceof InsnNode && in.getOpcode() == Opcodes.IRETURN) return null;
            }
        }
        return null;
    }

    static List<String> scanRegisterIcons(ClassNode cn) {
        List<String> out = new ArrayList<>();
        for (MethodNode mn : cn.methods) {
            if (!mn.name.startsWith("func_149651_a") && !mn.name.equals("registerBlockIcons")) continue;
            for (AbstractInsnNode in : mn.instructions.toArray()) {
                if (in instanceof MethodInsnNode min && min.name.equals("registerIcon")) {
                    AbstractInsnNode prev = in.getPrevious() == null ? null : in.getPrevious();
                    for (int k = 0; k < 4 && prev != null; k++) { if (prev instanceof LdcInsnNode l) { if (l.cst instanceof String) out.add((String) l.cst); break; } prev = prev.getPrevious(); }
                }
            }
        }
        return out;
    }

    static String returnTypeOf(ClassNode cn, String methodSrg, Map<String, byte[]> all) {
        for (MethodNode mn : cn.methods) {
            if (mn.name.equals(methodSrg) || mn.name.equals(named(cn.name, methodSrg, mn.desc))) {
                String d = mn.desc;
                return d.substring(d.indexOf(')') + 1).replace('/', '.');
            }
            // best-effort: the client-side GUI method returns a Screen
        }
        return "?";
    }

    /** Block->TileEntity (createTileEntity / createNewTileEntity) + per-metadata wiring (generic). */
    static void scanBlockTes(ClassNode cn, Map<String, List<String>> blockTeByMeta) {
        String block = cn.name;
        boolean isBlock = false;
        for (String b : META.get(block) == null ? new ArrayList<String>() : META.get(block).bases) {
            String nb = b.startsWith("mtn/minecraft_layer/") ? b.substring("mtn/minecraft_layer/".length()) : b;
            if (nb.equals("net/minecraft/block/Block")) isBlock = true;
        }
        if (!isBlock) return;
        for (MethodNode mn : cn.methods) {
            if (!mn.name.startsWith("func_149915_a") && !mn.name.equals("createTileEntity") && !mn.name.equals("createNewTileEntity")) continue;
            Integer meta = null;
            for (AbstractInsnNode in : mn.instructions.toArray()) {
                if (in instanceof TypeInsnNode tin && tin.getOpcode() == Opcodes.NEW && !tin.desc.startsWith("net/") && !tin.desc.contains("Block")) {
                    String te = tin.desc.replace('/', '.');
                    String label = meta == null ? "?" : ("meta:" + meta);
                    blockTeByMeta.computeIfAbsent(block, k -> new ArrayList<>());
                    if (!blockTeByMeta.get(block).contains(label + " -> " + te)) blockTeByMeta.get(block).add(label + " -> " + te);
                } else if (in instanceof IntInsnNode iin) { meta = iin.operand; }
                else if (in instanceof LdcInsnNode l && l.cst instanceof Integer) { meta = (Integer) l.cst; }
                else if (in instanceof InsnNode in2 && in2.getOpcode() == Opcodes.IRETURN) { meta = null; }
            }
        }
    }

    static String methodMcp(String owner, String srg, String desc) {
        if (srg == null || !srg.startsWith("func_")) return srg == null ? "" : srg;
        String[] c = R.methodCandidates(srg);
        return c != null && c.length > 0 && c[0] != null ? c[0] : srg;
    }

    static String named(String owner, String srg, String desc) {
        String[] c = srg.startsWith("field_") ? R.fieldCandidates(srg) : R.methodCandidates(srg);
        return c != null && c.length > 0 && c[0] != null ? c[0] : srg;
    }

    static void scanTextures(ClassNode cn, List<String> out) {
        for (MethodNode mn : cn.methods) {
            for (AbstractInsnNode in : mn.instructions.toArray()) {
                if (in instanceof TypeInsnNode tin && tin.getOpcode() == Opcodes.NEW && tin.desc.equals("net/minecraft/util/ResourceLocation")) {
                    AbstractInsnNode p = in.getNext();
                    for (int k = 0; k < 4 && p != null; k++) {
                        if (p instanceof LdcInsnNode l && l.cst instanceof String && ((String) l.cst).contains("/") && ((String) l.cst).length() > 4) { out.add((String) l.cst); break; }
                        p = p.getNext();
                    }
                } else if (in instanceof LdcInsnNode l && l.cst instanceof String s && (s.endsWith("chest.png") || s.contains("chest") || s.contains("textures/") || s.contains(":")) && s.length() > 4 && !out.contains(s) && out.size() < 60) {
                    out.add(s);
                }
            }
        }
    }

    // ---- tiny JSON emitter ------------------------------------------------------------------------
    static String json(String s) { return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""; }
    static String jsonArrStr(Collection<String> l) {
        StringBuilder sb = new StringBuilder("[");
        boolean f = true; for (String s : l) { if (!f) sb.append(", "); sb.append(json(s)); f = false; }
        return sb.append("]").toString();
    }
    static String jsonArr(List<Map<String, Object>> arr) {
        StringBuilder sb = new StringBuilder("[");
        boolean f = true;
        for (Map<String, Object> m : arr) {
            if (!f) sb.append(", ");
            sb.append(jsonObj(m));
            f = false;
        }
        return sb.append("]").toString();
    }
    static String jsonObj(Map<String, Object> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean f = true;
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (!f) sb.append(", ");
            sb.append(json(e.getKey())).append(": ");
            Object v = e.getValue();
            if (v instanceof Integer) sb.append(v);
            else if (v instanceof List) { @SuppressWarnings("unchecked") List<Object> l = (List<Object>) v; sb.append(items(l)); }
            else sb.append(json(String.valueOf(v)));
            f = false;
        }
        return sb.append("}").toString();
    }
    static String items(List<Object> l) {
        StringBuilder sb = new StringBuilder("[");
        boolean f = true;
        for (Object o : l) { if (!f) sb.append(", "); if (o instanceof Integer || o instanceof Long) sb.append(o); else sb.append(json(String.valueOf(o))); f = false; }
        return sb.append("]").toString();
    }
}
