package mtn.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Mod-Transmuder-Next core — runtime transform registry (loader orchestration). Versioned modules
 * register their {@link Transform}s (typically under a versioned namespace prefix such as
 * {@code mtn/} or {@code org/lwjgl/opengl/LinuxDisplay}) and the loader runs the pipeline
 * automatically at defineClass time.
 */
public final class TransformRegistry {

    private static final class Entry {
        final String prefix;      // null -> matches every class
        final Transform transform;
        Entry(String prefix, Transform transform) {
            this.prefix = prefix;
            this.transform = transform;
        }
        boolean matches(String internalName) {
            return prefix == null || (internalName != null && internalName.startsWith(prefix));
        }
    }

    private final List<Entry> entries = new ArrayList<Entry>();

    /** Register a transform for the classes whose internal name starts with {@code namePrefix}
     *  (or all classes when {@code namePrefix == null}). Returns {@code this} for chaining. */
    public TransformRegistry register(String namePrefix, Transform t) {
        entries.add(new Entry(namePrefix, t));
        return this;
    }

    /** True when no transforms are registered. */
    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Run every registered transform whose prefix matches {@code internalName}, in order. */
    public byte[] run(String internalName, byte[] bytes) {
        byte[] out = bytes;
        for (Entry e : entries) {
            if (e.matches(internalName)) out = e.transform.apply(internalName, out);
        }
        return out;
    }
}
