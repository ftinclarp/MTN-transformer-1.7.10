package mtn.core;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Mod-Transmuder-Next core — {@code -Dphantom.*} runtime configuration, folded into typed fields.
 * Version-agnostic: these are orchestrator/host wiring properties, none of which reference any game
 * version. UI/side flags (touch/selftest/coverage/…) are read by the host directly from
 * {@link System#getProperty}; this config owns what the URL assembler and the host loader legs need.
 */
public final class RuntimeConfig {

    /** Relocated phantom class output dir (read-only ref to the 1.7.10 build). */
    public final String classesDir;
    /** MTN-layer-1.7.10 merged payload jar (single-jar mode; replaces forgeJar+classes). */
    public final String layerJar;
    /** FORGE-001 legacy: mtn-named Forge 1.7.10 jar prepended (URL first-wins). */
    public final String forgeJar;
    /** FORGE-002 legacy/extra: launchwrapper/asm/transformer/fake-api etc., after the payload. */
    public final List<String> extraJars;
    /** 1.7.10 runtime libraries (LWJGL2, log4j, netty, …). */
    public final List<String> libs;
    public final String jar17;
    public final String natives;
    public final String assets;
    public final String gamedir;
    public final String modsDir;
    public final String modsEntry;
    public final String mcpCsvDir;
    public final String classDump;   // TESTS-REAL-001 PART A loader byte[] dump dir (honest coverage)

    private RuntimeConfig(Builder b) {
        this.classesDir = b.classesDir;
        this.layerJar = b.layerJar;
        this.forgeJar = b.forgeJar;
        this.extraJars = new ArrayList<String>(b.extraJars);
        this.libs = new ArrayList<String>(b.libs);
        this.jar17 = b.jar17;
        this.natives = b.natives;
        this.assets = b.assets;
        this.gamedir = b.gamedir;
        this.modsDir = b.modsDir;
        this.modsEntry = b.modsEntry;
        this.mcpCsvDir = b.mcpCsvDir;
        this.classDump = b.classDump;
    }

    /** Read the well-known {@code -Dphantom.*} properties from the environment. */
    public static RuntimeConfig fromSystem() {
        Builder b = new Builder()
            .classesDir(System.getProperty("phantom.classes", ""))
            .layerJar(System.getProperty("phantom.layerJar", ""))
            .forgeJar(System.getProperty("phantom.forgeJar", ""))
            .jar17(System.getProperty("phantom.jar17", ""))
            .natives(System.getProperty("phantom.natives", ""))
            .assets(System.getProperty("phantom.assets", ""))
            .gamedir(System.getProperty("phantom.gamedir", "/tmp/phantom-run"))
            .modsDir(System.getProperty("phantom.modsDir", ""))
            .modsEntry(System.getProperty("phantom.modsEntry", ""))
            .mcpCsvDir(System.getProperty("phantom.mcpCsvDir", "/mnt/Storage/dev/projects/java/mtn/MTN-1.7.10-mcp/mcp/conf"))
            .classDump(System.getProperty("phantom.classDump", ""));
        splitAndAdd(b, System.getProperty("phantom.extraJars", ""), b.extraJars);
        splitAndAdd(b, System.getProperty("phantom.libs", ""), b.libs);
        return b.build();
    }

    private static void splitAndAdd(Builder b, String pathSepList, List<String> into) {
        if (pathSepList == null || pathSepList.isEmpty()) return;
        for (String p : pathSepList.split(File.pathSeparator)) {
            if (p != null && !p.isEmpty()) into.add(p);
        }
    }

    /** Split a {@link File#pathSeparator} list (e.g. that built by the Gradle host). */
    public static List<String> splitList(String pathSepList) {
        List<String> out = new ArrayList<String>();
        if (pathSepList != null && !pathSepList.isEmpty()) {
            for (String p : pathSepList.split(File.pathSeparator)) {
                if (p != null && !p.isEmpty()) out.add(p);
            }
        }
        return out;
    }

    public String pathSeparatorJoinedExtraJars() {
        return String.join(File.pathSeparator, extraJars);
    }

    public String pathSeparatorJoinedLibs() {
        return String.join(File.pathSeparator, libs);
    }

    /** Builder (public so hosts may construct explicit configs, e.g. tests). */
    public static final class Builder {
        private String classesDir = "", layerJar = "", forgeJar = "", jar17 = "", natives = "",
                       assets = "", gamedir = "/tmp/phantom-run", modsDir = "", modsEntry = "",
                       mcpCsvDir = "", classDump = "";
        private final List<String> extraJars = new ArrayList<String>();
        private final List<String> libs = new ArrayList<String>();
        public Builder classesDir(String v) { this.classesDir = v == null ? "" : v; return this; }
        public Builder layerJar(String v) { this.layerJar = v == null ? "" : v; return this; }
        public Builder forgeJar(String v) { this.forgeJar = v == null ? "" : v; return this; }
        public Builder jar17(String v) { this.jar17 = v == null ? "" : v; return this; }
        public Builder natives(String v) { this.natives = v == null ? "" : v; return this; }
        public Builder assets(String v) { this.assets = v == null ? "" : v; return this; }
        public Builder gamedir(String v) { this.gamedir = v == null ? "" : v; return this; }
        public Builder modsDir(String v) { this.modsDir = v == null ? "" : v; return this; }
        public Builder modsEntry(String v) { this.modsEntry = v == null ? "" : v; return this; }
        public Builder mcpCsvDir(String v) { this.mcpCsvDir = v == null ? "" : v; return this; }
        public Builder classDump(String v) { this.classDump = v == null ? "" : v; return this; }
        public Builder extraJar(String v) { if (v != null && !v.isEmpty()) extraJars.add(v); return this; }
        public Builder lib(String v) { if (v != null && !v.isEmpty()) libs.add(v); return this; }
        public RuntimeConfig build() { return new RuntimeConfig(this); }
    }
}
