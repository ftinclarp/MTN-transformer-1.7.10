package example.phantom.launch;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** FML-ISOLATE-001: keep only the runtime mod jars as FML 1.7.10 discovery candidates.
 *  {@code ModDiscoverer.findClasspathMods} treats every file on the phantom URL set (the
 *  mtn-layer/transformer/fake-api Fabric library mods + all 1.7.10 mcp libraries + the vanilla
 *  1.7.10.jar) as a "minecraft related" mod-candidate source. Only the staged runtime mods matter:
 *  RUNTIME-001 relocates each {@code -Dphantom.modsDir} jar into {@code <gamedir>/relocated-mods/}
 *  and puts that relocated copy on the phantom URL set for FML discovery. Files OUTSIDE the phantom
 *  gamedir (Fabric mods staging dir, mcp libs, vanilla jar) are dropped so FML never scans them as
 *  1.7.10 mods. When no gamedir is configured the input set is returned unchanged (back-compat with
 *  standalone/legacy usage that does not set {@code phantom.gamedir}). */
public final class DiscoveryFilter {

    private DiscoveryFilter() {}

    public static File[] sourcesBeforeFml(File[] in) {
        if (in == null) return in;
        String gamedir = System.getProperty("phantom.gamedir", "");
        if (gamedir.isEmpty()) return in;
        File base = new File(gamedir);
        if (!base.isDirectory()) return in;
        List<File> keep = new ArrayList<File>();
        String basePath = base.getAbsolutePath();
        for (File f : in) {
            if (f == null) continue;
            if (f.getAbsolutePath().startsWith(basePath)) keep.add(f);
        }
        return keep.toArray(new File[0]);
    }
}
