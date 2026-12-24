package dev.superchunk.compat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Turning ModernFix options off: loaded or not yet, either form of its option class, and the user's own choice. */
public final class ModernFixCompatTest {

    /** As in ModernFix 5.24 and 5.27.8. */
    public static final class PrimitiveOption {
        public String by;

        public void addModOverride(boolean enabled, String mod) {
            this.by = enabled + " " + mod;
        }
    }

    public static final class ObjectOption {
        public String by;

        public void addModOverride(Object value, String mod) {
            this.by = value + " " + mod;
        }
    }

    public static final class UnknownOption {
    }

    public static void main(String[] args) throws Exception {
        PrimitiveOption primitive = new PrimitiveOption(), chosen = new PrimitiveOption();
        ObjectOption object = new ObjectOption();
        Map<String, Object> loaded = new LinkedHashMap<>();
        loaded.put("mixin.test.primitive", primitive);
        loaded.put("mixin.test.object", object);
        loaded.put("mixin.test.chosen", chosen);
        System.setProperty("modernfix.config.mixin.test.chosen", "true");
        String[] names = {"mixin.test.primitive", "mixin.test.object", "mixin.test.chosen", "mixin.test.missing"};
        List<String> changed = ModernFixCompat.switchOff(loaded, names);
        check(changed.equals(List.of("mixin.test.primitive", "mixin.test.object")), "changed " + changed);
        check("false superchunk".equals(primitive.by), "the boolean form: " + primitive.by);
        check("false superchunk".equals(object.by), "the Object form: " + object.by);
        check(chosen.by == null, "an option the user set was changed");

        changed = ModernFixCompat.switchOff(null, names);
        check(changed.equals(List.of("mixin.test.primitive", "mixin.test.object", "mixin.test.missing")), "by property: " + changed);
        check("false".equals(System.getProperty("modernfix.config.mixin.test.object")), "the property is not set");
        check("true".equals(System.getProperty("modernfix.config.mixin.test.chosen")), "the user's property was changed");

        boolean threw = false;
        try {
            ModernFixCompat.switchOff(Map.of("mixin.test.unknown", new UnknownOption()), new String[] {"mixin.test.unknown"});
        } catch (NoSuchMethodException e) {
            threw = true;
        }
        check(threw, "an option class without addModOverride must be reported");
        System.out.println("ModernFixCompat: loaded, not loaded, both option forms and the user's choice passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
