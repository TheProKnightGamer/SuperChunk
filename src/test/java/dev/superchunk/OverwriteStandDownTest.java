package dev.superchunk;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Regression checks for {@link OverwriteStandDown}.
 *
 * <p>Part one feeds made-up mixins to the matching rules: which injectors count as a clash with a
 * replaced method, how selectors are read, and that an obfuscated runtime's names are looked up.
 *
 * <p>Part two reads every registered SuperChunk mixin: one that replaces a method of its target
 * must be in {@code GIVES_WAY} or {@code STAYS} (so a new one has to be read and placed), no name
 * may be in both, and every listed name must still be a registered mixin that replaces a method or
 * redirects a call. A mixin that only redirects stays unless it is listed in {@code GIVES_WAY}.
 */
public final class OverwriteStandDownTest {

    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
    private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
    private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
    private static final String MODIFY_CONSTANT = "Lorg/spongepowered/asm/mixin/injection/ModifyConstant;";
    private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";
    private static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String UNIQUE = "Lorg/spongepowered/asm/mixin/Unique;";
    private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
    private static final String MODIFY_EXPRESSION = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
    private static final String MODIFY_RETURN = "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;";
    private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";

    public static void main(String[] args) throws Exception {
        rules();
        wildcards();
        int[] counts = classification();
        System.out.println("OverwriteStandDownTest: matching rules hold; " + counts[0] + " registered mixins, "
                + counts[1] + " replace a method (" + counts[2] + " give way, " + counts[3] + " stay), "
                + counts[4] + " only redirect calls (" + counts[5] + " give way)");
    }

    // ---- part one: the matching rules ----

    /** Sable's hook in ChunkMap: {@code method = "*"} on one call. Only a replaced method that had the call matters. */
    private static void wildcards() {
        UnaryOperator<String> same = UnaryOperator.identity();
        String ticking = "Lnet/minecraft/server/level/ChunkMap$DistanceManager;inEntityTickingRange(J)Z";
        MethodNode getPlayers = method("getPlayers", "(J)V");
        getPlayers.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/x/PlayerMap", "getAllPlayers", "()V"));
        getPlayers.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, "net/minecraft/x/ChunkMap", "level", "Lnet/minecraft/x/Level;"));
        getPlayers.instructions.add(new TypeInsnNode(Opcodes.NEW, "net/minecraft/x/Pos"));
        MethodNode tick = method("tick", "()V");
        tick.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/ChunkMap$DistanceManager", "inEntityTickingRange", "(J)Z"));
        ClassNode target = new ClassNode();
        target.name = "net/minecraft/x/ChunkMap";
        target.methods.addAll(List.of(getPlayers, tick));
        Set<String> without = Set.of("getPlayers(J)V"), with = Set.of("getPlayers(J)V", "tick()V");

        ClassNode sable = foreign(handler(site(WRAP_OPERATION, "*", "INVOKE", ticking)));
        check(OverwriteStandDown.clash(without, sable, same, target) == null, "a wildcard hook on a call the replaced method never made");
        String clash = OverwriteStandDown.clash(with, sable, same, target);
        check(clash != null && clash.contains("tick"), "a wildcard hook on a call a replaced method made: " + clash);
        check(OverwriteStandDown.clash(without, sable, same, null) != null, "without the class at hand a wildcard names every method");
        // the same hook naming the method outright is refused by Mixin wherever its call is
        check(OverwriteStandDown.clash(without, foreign(handler(site(WRAP_OPERATION, "getPlayers", "INVOKE", ticking))), same, target) != null,
                "a named method no longer counts");
        String[][] sites = {{"INVOKE", "Lnet/minecraft/x/PlayerMap;getAllPlayers()V"}, {"INVOKE_ASSIGN", "getAllPlayers"},
                {"FIELD", "Lnet/minecraft/x/ChunkMap;level:Lnet/minecraft/x/Level;"}, {"NEW", "net/minecraft/x/Pos"},
                {"NEW", "()Lnet/minecraft/x/Pos;"}, {"INVOKE", "Lnet/minecraft/x/PlayerMap;*"}, {"INVOKE", "/getAll.*/"},
                {"CONSTANT", "x"}, {"MIXINEXTRAS:EXPRESSION", "x"}};
        for (String[] site : sites) {
            check(OverwriteStandDown.clash(without, foreign(handler(site(REDIRECT, "*", site[0], site[1]))), same, target) != null,
                    "a wildcard hook that can be in the replaced method: " + site[0] + ' ' + site[1]);
        }
        String[][] elsewhere = {{"INVOKE", "getAllPlayers(I)V"}, {"INVOKE", "getPlayer"}, {"FIELD", "Lnet/minecraft/x/ChunkMap;level:I"},
                {"FIELD", "getAllPlayers"}, {"NEW", "net/minecraft/x/Other"}};
        for (String[] site : elsewhere) {
            String wrong = OverwriteStandDown.clash(without, foreign(handler(site(REDIRECT, "*", site[0], site[1]))), same, target);
            check(wrong == null, "a wildcard hook on something the method lacks: " + site[0] + ' ' + site[1] + ": " + wrong);
        }
        check(OverwriteStandDown.clash(without, foreign(handler(injector(REDIRECT, "*", at("INVOKE", -1)))), same, target) != null,
                "a wildcard hook without a target");
        check(OverwriteStandDown.clash(without, foreign(handler(injector(MODIFY_CONSTANT, "*"))), same, target) != null, "a wildcard hook without an @At");
        // names as the reference map gives them
        UnaryOperator<String> refmap = s -> s.equals("written") ? "Lnet/minecraft/x/PlayerMap;getAllPlayers()V" : s;
        check(OverwriteStandDown.clash(without, foreign(handler(site(REDIRECT, "*", "INVOKE", "written"))), refmap, target) != null,
                "a wildcard hook's target is resolved by the reference map");
    }

    private static void rules() {
        Set<String> replaced = new HashSet<>(List.of("getValue(DDD)D", "wrap(D)D"));
        UnaryOperator<String> same = UnaryOperator.identity();

        // entry and exit hooks are fine in a replacement
        noClash(replaced, foreign(handler(injector(INJECT, "getValue", at("HEAD", -1)))), same, "@Inject HEAD");
        noClash(replaced, foreign(handler(injector(INJECT, "getValue", at("RETURN", -1)))), same, "@Inject RETURN");
        noClash(replaced, foreign(handler(injector(INJECT, "getValue", at("TAIL", -1)))), same, "@Inject TAIL");
        noClash(replaced, foreign(handler(injector(MODIFY_RETURN, "getValue", at("RETURN", -1)))), same, "@ModifyReturnValue RETURN");
        noClash(replaced, foreign(handler(injector(MODIFY_VARIABLE, "getValue", at("HEAD", -1)))), same, "@ModifyVariable HEAD");
        noClash(replaced, foreign(handler(wrapMethod("getValue"))), same, "@WrapMethod");
        // hooks in other methods are nobody's business
        noClash(replaced, foreign(handler(injector(REDIRECT, "edgeValue", at("INVOKE", -1)))), same, "another method");
        noClash(replaced, foreign(handler(injector(REDIRECT, "getValue(D)D", at("INVOKE", -1)))), same, "another overload");
        noClash(replaced, foreign(handler(injector(INJECT, "@MixinSquared:Handler", at("INVOKE", -1)))), same, "a handler selector");
        // shadows and unique helpers are not replacements
        MethodNode shadow = method("getValue", "(DDD)D");
        shadow.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(SHADOW)));
        MethodNode unique = method("wrap", "(D)D");
        unique.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(UNIQUE)));
        noClash(replaced, foreign(shadow, unique), same, "@Shadow and @Unique");

        // anything inside the method clashes
        clash(replaced, foreign(handler(injector(REDIRECT, "getValue", at("INVOKE", -1)))), same, "@Redirect INVOKE");
        clash(replaced, foreign(handler(injector(INJECT, "getValue", at("INVOKE", -1)))), same, "@Inject INVOKE");
        clash(replaced, foreign(handler(injector(MODIFY_EXPRESSION, "wrap", at("FIELD", -1)))), same, "@ModifyExpressionValue FIELD");
        clash(replaced, foreign(handler(injector(MODIFY_CONSTANT, "wrap"))), same, "@ModifyConstant (no @At)");
        clash(replaced, foreign(handler(injector(INJECT, "getValue", at("HEAD", -1), at("INVOKE", -1)))), same, "HEAD plus INVOKE");
        // exits that depend on the body's shape or locals
        clash(replaced, foreign(handler(injector(INJECT, "getValue", at("RETURN", 1)))), same, "RETURN with an ordinal");
        clash(replaced, foreign(handler(injector(MODIFY_VARIABLE, "getValue", at("RETURN", -1)))), same, "@ModifyVariable RETURN");
        AnnotationNode capturing = injector(INJECT, "getValue", at("RETURN", -1));
        capturing.values.add("locals");
        capturing.values.add(new String[]{"Lorg/spongepowered/asm/mixin/injection/callback/LocalCapture;", "CAPTURE_FAILHARD"});
        clash(replaced, foreign(handler(capturing)), same, "RETURN capturing locals");
        MethodNode sugar = handler(injector(INJECT, "getValue", at("TAIL", -1)));
        @SuppressWarnings("unchecked")
        List<AnnotationNode>[] parameters = new List[]{new ArrayList<>(List.of(new AnnotationNode(LOCAL)))};
        sugar.invisibleParameterAnnotations = parameters;
        clash(replaced, foreign(sugar), same, "TAIL with @Local");
        // replacing the method outright
        MethodNode overwrite = method("getValue", "(DDD)D");
        overwrite.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(OVERWRITE)));
        clash(replaced, foreign(overwrite), same, "@Overwrite");
        clash(replaced, foreign(method("wrap", "(D)D")), same, "an unannotated method of the same signature");

        // selector forms
        clash(replaced, foreign(handler(injector(REDIRECT, "getValue(DDD)D", at("INVOKE", -1)))), same, "name with descriptor");
        clash(replaced, foreign(handler(injector(REDIRECT, "Lnet/minecraft/x/PerlinNoise;getValue(DDD)D", at("INVOKE", -1)))), same, "owner in front");
        clash(replaced, foreign(handler(injector(REDIRECT, "net/minecraft/x/PerlinNoise.wrap", at("INVOKE", -1)))), same, "dotted owner");
        clash(replaced, foreign(handler(injector(REDIRECT, "*", at("FIELD", -1)))), same, "wildcard");
        clash(replaced, foreign(handler(injector(REDIRECT, "get*", at("FIELD", -1)))), same, "prefix wildcard");
        noClash(replaced, foreign(handler(injector(REDIRECT, "edge*", at("FIELD", -1)))), same, "prefix wildcard of another name");
        clash(replaced, foreign(handler(injector(REDIRECT, "/^get.*/", at("FIELD", -1)))), same, "a regular expression (not understood)");
        clash(replaced, foreign(handler(injector(REDIRECT, "@Custom:thing", at("FIELD", -1)))), same, "an unknown dynamic selector");

        // an obfuscated runtime: the replaced methods have runtime names, the selector is looked up
        Set<String> srg = new HashSet<>(List.of("m_75408_(DDD)D"));
        UnaryOperator<String> refmap = s -> s.equals("getValue") ? "Lnet/minecraft/x/PerlinNoise;m_75408_(DDD)D" : s;
        clash(srg, foreign(handler(injector(REDIRECT, "getValue", at("INVOKE", -1)))), refmap, "selector resolved by the reference map");
        noClash(srg, foreign(handler(injector(REDIRECT, "edgeValue", at("INVOKE", -1)))), refmap, "another method, obfuscated runtime");

        // redirected calls: two redirects, or a redirect and an argument change, cannot share a site
        String join = "Lnet/minecraft/x/Shapes;joinIsNotEmpty(Lnet/minecraft/x/VoxelShape;Lnet/minecraft/x/VoxelShape;)Z";
        List<OverwriteStandDown.Site> ours = OverwriteStandDown.sites(
                foreign(handler(site(REDIRECT, "tryPlacingChildren", "INVOKE", join))), same);
        check(ours.size() == 1 && ours.get(0).redirect(), "one redirect site read: " + ours);
        siteClash(ours, foreign(handler(site(REDIRECT, "tryPlacingChildren", "INVOKE", join))), same, "two redirects of one call");
        siteClash(ours, foreign(handler(site(MODIFY_ARG, "tryPlacingChildren", "INVOKE", join))), same, "an argument change on a redirected call");
        siteClash(ours, foreign(handler(site(REDIRECT, "tryPlacingChildren(Lnet/minecraft/x/Piece;)V", "INVOKE",
                "Lnet/minecraft/x/SubShapes;joinIsNotEmpty(Lnet/minecraft/x/VoxelShape;Lnet/minecraft/x/VoxelShape;)Z"))), same, "another owner, same member");
        siteClash(ours, foreign(handler(site(REDIRECT, "*", "INVOKE", join))), same, "a wildcard method");
        noSiteClash(ours, foreign(handler(site(REDIRECT, "tryPlacingChildren", "INVOKE",
                "Lnet/minecraft/x/Shapes;joinUnoptimized(Lnet/minecraft/x/VoxelShape;Lnet/minecraft/x/VoxelShape;)Lnet/minecraft/x/VoxelShape;"))), same, "another call");
        noSiteClash(ours, foreign(handler(site(REDIRECT, "addPieces", "INVOKE", join))), same, "the same call in another method");
        noSiteClash(ours, foreign(handler(site(REDIRECT, "tryPlacingChildren", "FIELD", "Lnet/minecraft/x/Shapes;joinIsNotEmpty:Z"))), same, "a field of the same name");
        noSiteClash(ours, foreign(handler(site(WRAP_OPERATION, "tryPlacingChildren", "INVOKE", join))), same, "@WrapOperation chains");
        noSiteClash(ours, foreign(handler(site(INJECT, "tryPlacingChildren", "INVOKE", join))), same, "@Inject before the call");
        // two argument changes share a call; a redirect on it does not
        List<OverwriteStandDown.Site> args = OverwriteStandDown.sites(
                foreign(handler(site(MODIFY_ARG, "buildSurface", "INVOKE", join))), same);
        noSiteClash(args, foreign(handler(site(MODIFY_ARG, "buildSurface", "INVOKE", join))), same, "two argument changes");
        siteClash(args, foreign(handler(site(REDIRECT, "buildSurface", "INVOKE", join))), same, "a redirect on a call whose argument we change");
        // constructions and fields
        List<OverwriteStandDown.Site> news = OverwriteStandDown.sites(
                foreign(handler(site(REDIRECT, "getState", "NEW", "(J)Lnet/minecraft/x/LegacyRandomSource;"))), same);
        siteClash(news, foreign(handler(site(REDIRECT, "getState", "NEW", "net/minecraft/x/LegacyRandomSource"))), same, "the same construction, written two ways");
        noSiteClash(news, foreign(handler(site(REDIRECT, "getState", "NEW", "(J)Lnet/minecraft/x/XoroshiroRandomSource;"))), same, "another construction");
        List<OverwriteStandDown.Site> fields = OverwriteStandDown.sites(
                foreign(handler(site(REDIRECT, "*", "FIELD", "Lnet/minecraft/x/StructureStart;references:I"))), same);
        siteClash(fields, foreign(handler(site(REDIRECT, "getReferences", "FIELD", "Lnet/minecraft/x/StructureStart;references:I"))), same, "the same field");
        // an obfuscated runtime: both sides are looked up
        UnaryOperator<String> theirMap = str -> str.equals("tryPlacingChildren") ? "Lnet/minecraft/x/Placer;m_227264_(Lnet/minecraft/x/Piece;)V"
                : str.equals(join) ? "Lnet/minecraft/x/Shapes;m_83157_(Lnet/minecraft/x/VoxelShape;Lnet/minecraft/x/VoxelShape;)Z" : str;
        List<OverwriteStandDown.Site> srgOurs = OverwriteStandDown.sites(
                foreign(handler(site(REDIRECT, "m_227264_", "INVOKE", "Lnet/minecraft/x/Shapes;m_83157_(Lnet/minecraft/x/VoxelShape;Lnet/minecraft/x/VoxelShape;)Z"))), same);
        siteClash(srgOurs, foreign(handler(site(REDIRECT, "tryPlacingChildren", "INVOKE", join))), theirMap, "sites resolved by the reference map");

        // which methods a mixin replaces
        ClassNode target = new ClassNode();
        target.name = "net/minecraft/x/PerlinNoise";
        target.methods.add(method("getValue", "(DDD)D"));
        target.methods.add(method("equals", "(Ljava/lang/Object;)Z"));
        ClassNode mine = new ClassNode();
        mine.name = "dev/superchunk/x/MixinPerlinNoise";
        MethodNode ow = method("getValue", "(DDD)D");
        ow.visibleAnnotations = new ArrayList<>(List.of(new AnnotationNode(OVERWRITE)));
        mine.methods.add(ow);
        mine.methods.add(method("equals", "(Ljava/lang/Object;)Z")); // replaces the target's without an annotation
        mine.methods.add(method("helper", "()V"));                    // the target has no such method
        mine.methods.add(shadow);
        mine.methods.add(handler(injector(INJECT, "getValue", at("HEAD", -1))));
        Set<String> found = OverwriteStandDown.replaced(mine, target);
        check(found.equals(Set.of("getValue(DDD)D", "equals(Ljava/lang/Object;)Z")), "replaced methods: " + found);

        // the lists
        check(OverwriteStandDown.givesWay("dev.superchunk.com.ishland.c2me.opts.math.mixin.MixinPerlinNoiseSampler"), "a listed mixin gives way");
        check(OverwriteStandDown.givesWay("dev.superchunk.net.caffeinemc.mods.lithium.mixin.alloc.composter.ComposterMixin$ComposterBlockDummyInventoryMixin"),
                "a nested mixin goes with its outer class");
        check(!OverwriteStandDown.givesWay("dev.superchunk.com.ishland.vmp.mixins.playerwatching.MixinChunkMapGetPlayers"), "a mixin that stays");
        check(!OverwriteStandDown.givesWay("com.other.mod.MixinPerlinNoiseSampler"), "another mod's mixin is never ours to drop");
    }

    // ---- part two: every registered mixin that replaces a method is classified ----

    private static int[] classification() throws Exception {
        Path marker = Paths.get(OverwriteStandDownTest.class.getClassLoader().getResource("dev/superchunk/SuperChunk.class").toURI());
        Path classes = marker.getParent().getParent().getParent();
        Path resources = Paths.get(OverwriteStandDownTest.class.getClassLoader().getResource("superchunk.mixins.json").toURI()).getParent();
        // registered mixin classes, dotted, from every mixin config
        Set<String> registered = new TreeSet<>();
        Pattern entry = Pattern.compile("\"([A-Za-z0-9_.$]+)\"");
        try (Stream<Path> files = Files.list(resources)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.getFileName().toString().endsWith(".mixins.json"))::iterator) {
                String json = Files.readString(file, StandardCharsets.UTF_8);
                Matcher pkg = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
                if (!pkg.find()) {
                    continue;
                }
                for (String list : new String[]{"mixins", "client", "server"}) {
                    Matcher block = Pattern.compile("\"" + list + "\"\\s*:\\s*\\[([^\\]]*)\\]").matcher(json);
                    if (block.find()) {
                        Matcher name = entry.matcher(block.group(1));
                        while (name.find()) {
                            registered.add(pkg.group(1) + "." + name.group(1));
                        }
                    }
                }
            }
        }
        check(registered.size() > 300, "only " + registered.size() + " registered mixins found under " + resources);

        Set<String> replacing = new TreeSet<>();
        Set<String> claiming = new TreeSet<>();
        List<String> unplaced = new ArrayList<>();
        int gives = 0;
        int stays = 0;
        for (String name : registered) {
            if (!name.startsWith(OverwriteStandDown.OURS)) {
                continue;
            }
            Path file = classes.resolve(name.replace('.', '/') + ".class");
            if (!Files.exists(file)) {
                continue; // a client-only or optional mixin not compiled into this source set
            }
            ClassNode mixin = read(Files.readAllBytes(file));
            boolean replaces = false;
            for (String targetName : targets(mixin)) {
                ClassNode target = load(targetName);
                if (target == null) {
                    // a class of another mod (Distant Horizons): only its @Overwrites can be seen
                    target = new ClassNode();
                }
                replaces |= !OverwriteStandDown.replaced(mixin, target).isEmpty();
            }
            String relative = name.substring(OverwriteStandDown.OURS.length());
            if (replaces || !OverwriteStandDown.sites(mixin, UnaryOperator.identity()).isEmpty()) {
                claiming.add(relative);
            }
            if (!replaces) {
                continue;
            }
            replacing.add(relative);
            boolean way = OverwriteStandDown.givesWay(name);
            boolean stay = OverwriteStandDown.STAYS.contains(relative);
            if (way && stay) {
                throw new AssertionError(relative + " is in both GIVES_WAY and STAYS");
            }
            if (way) {
                gives++;
            } else if (stay) {
                stays++;
            } else {
                unplaced.add(relative);
            }
        }
        if (!unplaced.isEmpty()) {
            throw new AssertionError("mixins that replace a method of their target but are in neither GIVES_WAY nor STAYS "
                    + "(read each one, then list it in OverwriteStandDown):\n  " + String.join("\n  ", unplaced));
        }
        List<String> stale = new ArrayList<>();
        for (String listed : OverwriteStandDown.STAYS) {
            if (!replacing.contains(listed)) {
                stale.add("STAYS: " + listed);
            }
        }
        for (String listed : OverwriteStandDown.GIVES_WAY) {
            boolean used = false;
            for (String name : claiming) {
                used |= name.equals(listed) || name.startsWith(listed + "$");
            }
            if (!used) {
                stale.add("GIVES_WAY: " + listed);
            }
        }
        if (!stale.isEmpty()) {
            throw new AssertionError("listed in OverwriteStandDown but not a registered mixin that replaces a method "
                    + "(GIVES_WAY: or redirects a call):\n  "
                    + String.join("\n  ", stale));
        }
        int redirectOnly = 0;
        for (String name : claiming) {
            if (!replacing.contains(name) && OverwriteStandDown.givesWay(OverwriteStandDown.OURS + name)) {
                redirectOnly++;
            }
        }
        return new int[]{registered.size(), replacing.size(), gives, stays, claiming.size() - replacing.size(), redirectOnly};
    }

    private static ClassNode load(String internalName) throws Exception {
        try (InputStream in = OverwriteStandDownTest.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            return in == null ? null : read(in.readAllBytes());
        }
    }

    private static ClassNode read(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    @SuppressWarnings("unchecked")
    private static List<String> targets(ClassNode node) {
        List<String> targets = new ArrayList<>();
        for (List<AnnotationNode> annotations : Arrays.asList(node.invisibleAnnotations, node.visibleAnnotations)) {
            if (annotations == null) {
                continue;
            }
            for (AnnotationNode annotation : annotations) {
                if (!MIXIN.equals(annotation.desc) || annotation.values == null) {
                    continue;
                }
                for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                    Object value = annotation.values.get(i + 1);
                    if ("targets".equals(annotation.values.get(i))) {
                        for (String name : (List<String>) value) {
                            targets.add(name.replace('.', '/'));
                        }
                    } else if ("value".equals(annotation.values.get(i))) {
                        for (Type type : (List<Type>) value) {
                            targets.add(type.getInternalName());
                        }
                    }
                }
            }
        }
        return targets;
    }

    // ---- builders ----

    private static MethodNode method(String name, String desc) {
        return new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
    }

    private static int handlers;

    private static MethodNode handler(AnnotationNode injector) {
        MethodNode node = new MethodNode(Opcodes.ACC_PRIVATE, "other$handler" + handlers++, "()V", null, null);
        node.visibleAnnotations = new ArrayList<>(List.of(injector));
        return node;
    }

    private static AnnotationNode injector(String desc, String selector, AnnotationNode... ats) {
        AnnotationNode node = new AnnotationNode(desc);
        node.values = new ArrayList<>();
        node.values.add("method");
        node.values.add(new ArrayList<>(List.of(selector)));
        if (ats.length == 1) {
            node.values.add("at");
            node.values.add(ats[0]);
        } else if (ats.length > 1) {
            node.values.add("at");
            node.values.add(new ArrayList<>(List.of(ats)));
        }
        return node;
    }

    /** An injector with one {@code @At(value, target)}. */
    private static AnnotationNode site(String desc, String selector, String value, String target) {
        AnnotationNode at = at(value, -1);
        at.values.add("target");
        at.values.add(target);
        return injector(desc, selector, at);
    }

    private static void siteClash(List<OverwriteStandDown.Site> ours, ClassNode foreign, UnaryOperator<String> remap, String what) {
        check(OverwriteStandDown.siteClash(ours, OverwriteStandDown.sites(foreign, remap)) != null, "missed a site clash: " + what);
    }

    private static void noSiteClash(List<OverwriteStandDown.Site> ours, ClassNode foreign, UnaryOperator<String> remap, String what) {
        String clash = OverwriteStandDown.siteClash(ours, OverwriteStandDown.sites(foreign, remap));
        check(clash == null, "reported a site clash for " + what + ": " + clash);
    }

    private static AnnotationNode wrapMethod(String selector) {
        return injector(WRAP_METHOD, selector);
    }

    private static AnnotationNode at(String value, int ordinal) {
        AnnotationNode node = new AnnotationNode(AT);
        node.values = new ArrayList<>();
        node.values.add("value");
        node.values.add(value);
        if (ordinal >= 0) {
            node.values.add("ordinal");
            node.values.add(ordinal);
        }
        return node;
    }

    private static ClassNode foreign(MethodNode... methods) {
        ClassNode node = new ClassNode();
        node.name = "com/other/mod/MixinThing";
        node.methods.addAll(List.of(methods));
        return node;
    }

    private static void clash(Set<String> replaced, ClassNode foreign, UnaryOperator<String> remap, String what) {
        check(OverwriteStandDown.clash(replaced, foreign, remap, null) != null, "missed a clash: " + what);
    }

    private static void noClash(Set<String> replaced, ClassNode foreign, UnaryOperator<String> remap, String what) {
        String clash = OverwriteStandDown.clash(replaced, foreign, remap, null);
        check(clash == null, "reported a clash for " + what + ": " + clash);
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
