package mtn.forge_layer.cpw.mods.fml.common.registry;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import com.google.common.base.Throwables;
import org.apache.logging.log4j.Level;

import mtn.forge_layer.cpw.mods.fml.common.FMLLog;
import mtn.minecraft_layer.net.minecraft.block.Block;
import mtn.minecraft_layer.net.minecraft.init.Blocks;
import mtn.minecraft_layer.net.minecraft.item.Item;

/**
 * FORGE-005 JDK21-safe replacement for the stock FML 1.7.10
 * {@code mtn...cpw.mods.fml.common.registry.ObjectHolderRef}.
 *
 * The stock class makes @ObjectHolder static-final block/item fields writable via the JDK8
 * {@code sun.reflect.ReflectionFactory.newFieldAccessor(Field,boolean)} + {@code Field.modifiers}
 * hack; on JDK21 both are gone, so Loader.preinitializeMods -> ObjectHolderRegistry ->
 * new ObjectHolderRef -> makeWritable throws NoSuchMethodException ("fix the blocker" goal).
 *
 * This replacement keeps the EXACT constructor / isValid / apply contract (verified against the
 * remapped forge jar bytecode) but the write is performed with {@code sun.misc.Unsafe}
 * (staticFieldOffset/staticFieldBase + putObject), the standard JDK9+ way to set a static final
 * field at runtime, which works on every JDK. It is served VERBATIM by PhantomLaunchLoader for
 * this className (as resource __phantom_override/mtn/forge_layer/cpw/mods/fml/common/registry/
 * ObjectHolderRef.class inside phantom-launch-loader.jar), so no ASM surgery is needed.
 *
 * Note: phantom-launch-loader.jar is compiled with JDK8 class-file 52 (this class included via a
 * separate -d dir so it gets the __phantom_override/ path in the jar).
 */
class ObjectHolderRef {
    private Field field;
    private String injectedObject;
    private boolean isBlock;
    private boolean isItem;

    private static volatile sun.misc.Unsafe unsafe;

    ObjectHolderRef(Field field, String injectedObject, boolean isBlock) {
        this.field = field;
        this.isBlock = Block.class.isAssignableFrom(field.getType());
        this.isItem = Item.class.isAssignableFrom(field.getType());
        if (isBlock) {
            try {
                Object value = field.get(null);
                if (value == null || value == GameData.getBlockRegistry().getDefaultValue()) {
                    this.injectedObject = null;
                    this.field = null;
                    this.isBlock = false;
                    this.isItem = false;
                    return;
                }
                if (this.isBlock) {
                    this.injectedObject = GameData.getBlockRegistry().getNameForObject(value);
                } else if (this.isItem) {
                    this.injectedObject = GameData.getItemRegistry().getNameForObject(value);
                } else {
                    this.injectedObject = null;
                }
            } catch (Exception e) {
                throw Throwables.propagate(e);
            }
        } else {
            this.injectedObject = injectedObject;
        }
        if (this.injectedObject == null || !isValid()) {
            throw new IllegalStateException(String.format(
                    "The ObjectHolder annotation cannot apply to a field that is not an Item or Block (found : %s at %s.%s)",
                    field.getType().getName(), field.getClass().getName(), field.getName()));
        }
    }

    public boolean isValid() {
        return isBlock || isItem;
    }

    public void apply() {
        Object value;
        if (isBlock) {
            value = GameData.getBlockRegistry().getObject(injectedObject);
            if (value == Blocks.air) {
                value = null;
            }
        } else if (isItem) {
            value = GameData.getItemRegistry().getObject(injectedObject);
        } else {
            value = null;
        }
        if (value == null) {
            FMLLog.getLogger().log(Level.DEBUG,
                    "Unable to lookup {} for {}. This means the object wasn't registered. It's likely just mod options.",
                    new Object[] { injectedObject, field });
            return;
        }
        try {
            writeField(field, value);
        } catch (Exception e) {
            FMLLog.log(Level.WARN, e,
                    "Unable to set {} with value {} ({})",
                    new Object[] { field, value, injectedObject });
        }
    }

    /** static final write via Unsafe (JDK9+); non-static falls back to Field.set. */
    private static void writeField(Field f, Object value) throws Exception {
        sun.misc.Unsafe u = unsafe();
        if (Modifier.isStatic(f.getModifiers())) {
            u.putObject(u.staticFieldBase(f), u.staticFieldOffset(f), value);
        } else {
            f.setAccessible(true);
            f.set(null, value);
        }
    }

    /** sun.misc.Unsafe is exported (jdk.unsupported) but not opened; theUnsafe needs
     *  --add-opens jdk.unsupported/sun.misc=ALL-UNNAMED (added to the dev client in build.gradle). */
    private static sun.misc.Unsafe unsafe() throws Exception {
        sun.misc.Unsafe u = unsafe;
        if (u == null) {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafe = (sun.misc.Unsafe) f.get(null);
            u = unsafe;
        }
        return u;
    }
}
