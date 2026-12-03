package net.vulkanmod.mixin.compatibility.gl;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Verifies that every OpenGL compatibility mixin in vulkanmod.mixins.json targets
 * real declared methods on LWJGL classes and that no runtime bytecode directly
 * references a non-interface @Mixin class (which SpongeMixin rejects on Fabric).
 *
 * Usage:
 *   java ... net.vulkanmod.mixin.compatibility.gl.GlMixinTargetContractSmokeTest <mod-jar> <lwjgl-opengl-jar>
 */
public final class GlMixinTargetContractSmokeTest {
    private static final String MIXIN_ANNOTATION = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String OVERWRITE_ANNOTATION = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String MIXIN_PACKAGE_PREFIX = "net/vulkanmod/mixin/";
    private static final String GL_MIXIN_PREFIX = "net/vulkanmod/mixin/compatibility/gl/";

    private GlMixinTargetContractSmokeTest() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: GlMixinTargetContractSmokeTest <mod-jar> <lwjgl-opengl-jar>");
        }
        Path modJar = Path.of(args[0]);
        Path lwjglJar = Path.of(args[1]);
        if (!Files.isRegularFile(modJar)) {
            throw new IllegalArgumentException("Mod jar not found: " + modJar);
        }
        if (!Files.isRegularFile(lwjglJar)) {
            throw new IllegalArgumentException("LWJGL OpenGL jar not found: " + lwjglJar);
        }

        List<String> failures = new ArrayList<>();
        int checkedOverwrites = 0;
        int checkedGlMixins = 0;

        Map<String, ClassNode> lwjglClasses = loadClasses(lwjglJar);
        Map<String, ClassNode> modClasses = loadClasses(modJar);
        Set<String> declaredMixins = readDeclaredMixins(modJar);

        Set<String> nonInterfaceMixins = new HashSet<>();
        for (String mixinInternal : declaredMixins) {
            ClassNode node = modClasses.get(mixinInternal);
            if (node == null) {
                failures.add("Declared mixin missing from jar: " + mixinInternal);
                continue;
            }
            if ((node.access & Opcodes.ACC_INTERFACE) == 0) {
                nonInterfaceMixins.add(mixinInternal);
            }
        }

        for (String mixinInternal : declaredMixins) {
            if (!mixinInternal.startsWith(GL_MIXIN_PREFIX)) {
                continue;
            }
            ClassNode mixinNode = modClasses.get(mixinInternal);
            if (mixinNode == null) {
                continue;
            }
            checkedGlMixins++;

            List<String> targets = extractMixinTargets(mixinNode);
            if (targets.isEmpty()) {
                failures.add("GL mixin has no @Mixin target: " + mixinInternal);
                continue;
            }

            for (String targetInternal : targets) {
                ClassNode targetNode = lwjglClasses.get(targetInternal);
                if (targetNode == null) {
                    failures.add("GL mixin target class not found in lwjgl-opengl jar: "
                            + mixinInternal + " -> " + targetInternal);
                    continue;
                }

                Map<String, MethodNode> targetMethods = new HashMap<>();
                for (MethodNode tm : targetNode.methods) {
                    targetMethods.put(tm.name + tm.desc, tm);
                }

                for (MethodNode mm : mixinNode.methods) {
                    if (!hasAnnotation(mm, OVERWRITE_ANNOTATION)) {
                        continue;
                    }
                    checkedOverwrites++;
                    String key = mm.name + mm.desc;
                    MethodNode matched = targetMethods.get(key);
                    if (matched == null) {
                        failures.add("Invalid @Overwrite in " + mixinInternal + " -> " + targetInternal
                                + ": " + key + " is not declared on target class");
                    } else if (((mm.access & Opcodes.ACC_STATIC) == 0) != ((matched.access & Opcodes.ACC_STATIC) == 0)) {
                        failures.add("Static mismatch for @Overwrite in " + mixinInternal + " -> " + targetInternal
                                + ": " + key);
                    }
                }
            }
        }

        for (ClassNode cls : modClasses.values()) {
            for (MethodNode method : cls.methods) {
                if (method.instructions == null) {
                    continue;
                }
                for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    String owner = null;
                    if (insn instanceof MethodInsnNode mi) {
                        owner = mi.owner;
                    } else if (insn instanceof FieldInsnNode fi) {
                        owner = fi.owner;
                    } else if (insn instanceof TypeInsnNode ti) {
                        owner = ti.desc;
                    } else if (insn instanceof InvokeDynamicInsnNode indy && indy.bsmArgs != null) {
                        for (Object arg : indy.bsmArgs) {
                            if (arg instanceof Handle handle && nonInterfaceMixins.contains(handle.getOwner())
                                    && !handle.getOwner().equals(cls.name)
                                    && !cls.name.startsWith(handle.getOwner() + "$")) {
                                failures.add("Direct invokedynamic reference to @Mixin class " + handle.getOwner()
                                        + " from " + cls.name + "." + method.name + method.desc);
                            }
                        }
                    }
                    if (owner != null && nonInterfaceMixins.contains(owner)
                            && !owner.equals(cls.name)
                            && !cls.name.startsWith(owner + "$")) {
                        failures.add("Direct bytecode reference to @Mixin class " + owner
                                + " from " + cls.name + "." + method.name + method.desc);
                    }
                }
            }
        }

        if (checkedGlMixins == 0) {
            throw new AssertionError("Expected at least one GL mixin in vulkanmod.mixins.json");
        }

        if (!failures.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("GL mixin contract check failed with ").append(failures.size()).append(" violation(s):\n");
            int limit = Math.min(failures.size(), 40);
            for (int i = 0; i < limit; i++) {
                sb.append("  - ").append(failures.get(i)).append('\n');
            }
            if (failures.size() > limit) {
                sb.append("  ... and ").append(failures.size() - limit).append(" more\n");
            }
            throw new AssertionError(sb.toString());
        }

        System.out.println("GlMixinTargetContractSmokeTest passed: "
                + checkedGlMixins + " GL mixins, "
                + checkedOverwrites + " @Overwrite methods verified, 0 direct @Mixin bytecode references.");
    }

    private static Map<String, ClassNode> loadClasses(Path jarPath) throws IOException {
        Map<String, ClassNode> result = new HashMap<>();
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".class")
                        && !entry.getName().startsWith("META-INF/")) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        ClassNode node = new ClassNode();
                        new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                        result.put(node.name, node);
                    }
                }
            }
        }
        return result;
    }

    private static Set<String> readDeclaredMixins(Path modJar) throws IOException {
        try (ZipFile zip = new ZipFile(modJar.toFile())) {
            ZipEntry entry = zip.getEntry("vulkanmod.mixins.json");
            if (entry == null) {
                throw new IllegalStateException("vulkanmod.mixins.json not found in " + modJar);
            }
            String json;
            try (InputStream in = zip.getInputStream(entry)) {
                json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Set<String> mixins = new HashSet<>();
            for (String section : List.of("mixins", "client")) {
                Pattern secPattern = Pattern.compile("\"" + section + "\"\\s*:\\s*\\[(.*?)]", Pattern.DOTALL);
                Matcher secMatcher = secPattern.matcher(json);
                if (secMatcher.find()) {
                    Matcher strMatcher = Pattern.compile("\"([^\"]+)\"").matcher(secMatcher.group(1));
                    while (strMatcher.find()) {
                        mixins.add(MIXIN_PACKAGE_PREFIX + strMatcher.group(1).replace('.', '/'));
                    }
                }
            }
            return mixins;
        }
    }

    private static List<String> extractMixinTargets(ClassNode node) {
        List<String> targets = new ArrayList<>();
        List<AnnotationNode> all = new ArrayList<>();
        if (node.visibleAnnotations != null) all.addAll(node.visibleAnnotations);
        if (node.invisibleAnnotations != null) all.addAll(node.invisibleAnnotations);
        for (AnnotationNode ann : all) {
            if (!MIXIN_ANNOTATION.equals(ann.desc) || ann.values == null) {
                continue;
            }
            for (int i = 0; i + 1 < ann.values.size(); i += 2) {
                String key = (String) ann.values.get(i);
                Object val = ann.values.get(i + 1);
                if ("value".equals(key) && val instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Type type) {
                            targets.add(type.getInternalName());
                        }
                    }
                } else if ("targets".equals(key) && val instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof String s) {
                            targets.add(s.replace('.', '/'));
                        }
                    }
                }
            }
        }
        return targets;
    }

    private static boolean hasAnnotation(MethodNode method, String desc) {
        if (method.visibleAnnotations != null) {
            for (AnnotationNode ann : method.visibleAnnotations) {
                if (desc.equals(ann.desc)) return true;
            }
        }
        if (method.invisibleAnnotations != null) {
            for (AnnotationNode ann : method.invisibleAnnotations) {
                if (desc.equals(ann.desc)) return true;
            }
        }
        return false;
    }
}
