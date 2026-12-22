package example.phantom.launch;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** FML-ISOLATE-001: keep only the runtime mod jars as FML 1.7.10 discovery candidates.
 *  {@code ModDiscoverer.findClasspathMods} treats every file on the phantom URL set (the
 *  mtn-layer/transformer/fake-api Fabric library mods + all 1.7.10 mcp libraries + the vanilla
 *  1.7.10.jar) as a "minecraft related" mod-candidate source. Only the staged runtime mods matter:
 *  RUNTIME-001 relocates each mod jar into {@code <gamedir>/relocated-mods/} (or, MTN-PAYLOAD-001,
 *  into {@code <configDir>/mtn/1.7.10/relocated-mods/}) and puts that relocated copy on the phantom
 *  URL set for FML discovery. Files OUTSIDE the phantom gamedir or the payload extraction root
 *  (Fabric mods staging dir, mcp libs, vanilla jar) are dropped so FML never scans them as
 *  1.7.10 mods. Roots = {@code phantom.gamedir} plus each path-sep entry of
 *  {@code phantom.discoveryRoots} (the host sets this to the extracted payload dir so the
 *  zero-flag auto-detected mods are still discovered). When no root is configured the input set is
 *  returned unchanged (back-compat with standalone/legacy usage). */
public final class DiscoveryFilter {

    private DiscoveryFilter() {}

    public static File[] sourcesBeforeFml(File[] in) {
        if (in == null) return in;
        List<String> roots = new ArrayList<String>();
        String gamedir = System.getProperty("phantom.gamedir", "");
        if (!gamedir.isEmpty()) roots.add(gamedir);
        String extra = System.getProperty("phantom.discoveryRoots", "");
        if (!extra.isEmpty()) {
            for (String r : extra.split(java.io.File.pathSeparator)) {
                if (r != null && !r.isEmpty()) roots.add(r);
            }
        }
        if (roots.isEmpty()) return in;
        List<File> rootFiles = new ArrayList<File>();
        for (String r : roots) {
            File rf = new File(r);
            if (rf.isDirectory()) rootFiles.add(rf);
        }
        if (rootFiles.isEmpty()) return in;
        List<File> keep = new ArrayList<File>();
        for (File f : in) {
            if (f == null) continue;
            String fp = f.getAbsolutePath();
            for (File rf : rootFiles) {
                if (fp.startsWith(rf.getAbsolutePath())) { keep.add(f); break; }
            }
        }
        return keep.toArray(new File[0]);
    }
}
