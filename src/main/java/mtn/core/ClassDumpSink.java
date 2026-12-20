package mtn.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Mod-Transmuder-Next core — dump the exact byte[] a loader passes to {@code defineClass}
 * (post-transform, pre-define) for the coverage namespaces, so a JaCoCo report built against the
 * dump has byte-exact CRCs. Version-agnostic: which name prefixes to capture is a parameter
 * (TESTS-REAL-001 PART A passes the {@code mtn.minecraft_layer.*} / {@code mtn.forge_layer.*} set).
 * Never throws out of the loader: failures are logged on stdout and swallowed.
 */
public final class ClassDumpSink {

    private final File dir;
    private final String[] prefixes;

    public ClassDumpSink(String dumpDir, String... prefixes) {
        this.dir = (dumpDir == null || dumpDir.isEmpty()) ? null : new File(dumpDir);
        this.prefixes = (prefixes == null || prefixes.length == 0)
                ? new String[]{ "mtn/minecraft_layer/", "mtn/forge_layer/" }
                : prefixes;
    }

    public boolean enabled() {
        return dir != null;
    }

    /** Write {@code bytes} for {@code internalName} if enabled and within a captured prefix. */
    public void write(String internalName, byte[] bytes) {
        if (dir == null) return;
        boolean captured = false;
        for (String p : prefixes) {
            if (internalName != null && internalName.startsWith(p)) { captured = true; break; }
        }
        if (!captured) return;
        try {
            File f = new File(dir, internalName + ".class");
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            Files.write(f.toPath(), bytes);
        } catch (IOException e) {
            System.out.println("[phantom-dump] failed to write " + internalName + ": " + e);
        }
    }
}
