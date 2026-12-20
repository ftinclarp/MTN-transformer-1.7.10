package mtn.core;

/**
 * Mod-Transmuder-Next core — bytecode transform SPI. A {@link Transform} receives the raw class
 * bytes (as resolved from the payload) and returns the bytes to be defined. Version-agnostic: the
 * predicate (e.g. which classes / which name-prefix) is the implementor's choice; this interface
 * itself knows nothing about any game version.
 */
public interface Transform {
    /**
     * @param internalName  class internal name (slashes, no trailing .class) or {@code null}
     * @param bytes         the current class bytes
     * @return the resulting bytes (may be the same instance)
     */
    byte[] apply(String internalName, byte[] bytes);
}
