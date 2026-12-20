package mtn.core;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Mod-Transmuder-Next core — assemble the phantom class-loader URL set from a {@link RuntimeConfig}.
 * Version-agnostic: it orders external inputs by first-wins (URL order = class resolution priority)
 * without knowing what any of them contain. Two payload modes:
 *   <ul>
 *     <li><b>single-jar mode</b> — {@code -Dphantom.layerJar} (the MTN-layer-1.7.10 merged payload) is
 *         prepended and the raw forge/classes inputs are NOT added separately;</li>
 *     <li><b>legacy mode</b> — {@code -Dphantom.forgeJar} then the {@code phantom.classes} dir, as
 *         before MTN-REARCH-001.</li>
 *   </ul>
 * After {@code extraJars} come the 1.7.10 runtime {@code libs} and {@code jar17}. Staged mod jars
 * (relocated by the host/transformer) are appended by the caller afterwards.
 */
public final class UrlAssembler {

    private final RuntimeConfig cfg;

    public UrlAssembler(RuntimeConfig cfg) {
        this.cfg = cfg;
    }

    /** Whether a phantom payload is available (layer jar with a real file, or a classes dir). */
    public boolean enabled() {
        if (!cfg.layerJar.isEmpty() && new File(cfg.layerJar).isFile()) return true;
        return !cfg.classesDir.isEmpty() && new File(cfg.classesDir).isDirectory();
    }

    /** True when running in single-jar (layer) payload mode. */
    public boolean layerMode() {
        return !cfg.layerJar.isEmpty() && new File(cfg.layerJar).isFile();
    }

    /** Build the base URL list (payload + extras + libs + jar17). Caller may append staged mods. */
    public List<URL> build() throws MalformedURLException {
        List<URL> urls = new ArrayList<URL>();
        if (layerMode()) {
            urls.add(new File(cfg.layerJar).toURI().toURL());
        } else {
            if (!cfg.forgeJar.isEmpty() && new File(cfg.forgeJar).isFile()) {
                urls.add(new File(cfg.forgeJar).toURI().toURL());
            }
            if (!cfg.classesDir.isEmpty() && new File(cfg.classesDir).isDirectory()) {
                urls.add(new File(cfg.classesDir).toURI().toURL());
            }
        }
        for (String p : cfg.extraJars) {
            if (p.isEmpty() || !new File(p).isFile()) continue;
            urls.add(new File(p).toURI().toURL());
        }
        for (String p : cfg.libs) {
            if (p.isEmpty()) continue;
            urls.add(new File(p).toURI().toURL());
        }
        if (!cfg.jar17.isEmpty() && new File(cfg.jar17).isFile()) {
            urls.add(new File(cfg.jar17).toURI().toURL());
        }
        return urls;
    }
}
