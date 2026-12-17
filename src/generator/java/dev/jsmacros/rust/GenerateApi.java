// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.File;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.TypeAnnotation;
import java.lang.classfile.attribute.LocalVariableInfo;
import java.lang.classfile.attribute.MethodParameterInfo;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import xyz.wagyourtail.jsmacros.core.MethodWrapper;
import xyz.wagyourtail.jsmacros.core.event.Event;
import xyz.wagyourtail.jsmacros.core.event.EventFilterer;
import xyz.wagyourtail.jsmacros.core.library.Library;

public final class GenerateApi {
    private static final Set<String> RUST_KEYWORDS = Set.of(
        "as", "async", "await", "break", "const", "continue", "dyn", "else", "enum", "extern",
        "false", "fn", "for", "gen", "if", "impl", "in", "let", "loop", "match", "mod", "move",
        "mut", "pub", "ref", "return", "static", "struct", "trait", "true", "try", "type",
        "unsafe", "use", "where", "while", "abstract", "become", "box", "do", "final", "macro",
        "override", "priv", "typeof", "unsized", "virtual", "yield"
    );
    private static final Set<String> PATH_KEYWORDS = Set.of("self", "Self", "super", "crate");
    private static final Set<String> OBJECT_METHOD_NAMES = Set.of(
        "equals", "hashCode", "toString", "notify", "notifyAll", "wait"
    );
    private static final Set<String> SEED_PREFIXES = Set.of(
        "xyz.wagyourtail.jsmacros.api.",
        "xyz.wagyourtail.jsmacros.core.library.impl.classes.",
        "xyz.wagyourtail.jsmacros.client.api.classes.",
        "xyz.wagyourtail.jsmacros.client.api.helper."
    );

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: GenerateApi <output-api.rs> <classes-dir>...");
        }
        BytecodeMeta meta = new BytecodeMeta();
        Map<String, Class<?>> libraries = new TreeMap<>();
        Map<String, Class<?>> events = new TreeMap<>();
        List<Class<?>> seeds = new ArrayList<>();
        ClassLoader loader = GenerateApi.class.getClassLoader();

        for (int i = 1; i < args.length; i++) {
            Path root = Path.of(args[i]);
            if (!Files.isDirectory(root)) continue;
            List<Path> classFiles;
            try (var stream = Files.walk(root)) {
                classFiles = stream.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            }
            for (Path path : classFiles) {
                byte[] bytes = Files.readAllBytes(path);
                meta.scan(bytes);
                String rel = root.relativize(path).toString().replace(File.separatorChar, '.');
                String className = rel.substring(0, rel.length() - 6);
                if (!isCandidateName(className)) continue;
                Class<?> type;
                try {
                    type = Class.forName(className, false, loader);
                } catch (Throwable ignored) {
                    continue;
                }
                if (!isLoadablePublic(type)) continue;
                Library lib = type.getAnnotation(Library.class);
                if (lib != null && !Modifier.isAbstract(type.getModifiers()) && lib.languages().length == 0) {
                    if (libraries.put(lib.value(), type) != null) {
                        throw new IllegalStateException("Duplicate library " + className);
                    }
                    seeds.add(type);
                }
                Event event = type.getAnnotation(Event.class);
                if (event != null) {
                    if (events.put(event.value(), type) != null) {
                        throw new IllegalStateException("Duplicate event " + event.value());
                    }
                    seeds.add(type);
                    if (event.filterer() != EventFilterer.class) {
                        seeds.add(event.filterer());
                    }
                }
                if (SEED_PREFIXES.stream().anyMatch(className::startsWith)) {
                    seeds.add(type);
                }
            }
        }
        if (libraries.isEmpty()) {
            throw new IllegalStateException("No JsMacros libraries found");
        }

        Set<Class<?>> discovered = discoverClosure(seeds);
        Map<Class<?>, String> rustNames = assignRustNames(discovered);
        Set<Class<?>> libraryOwners = new HashSet<>(libraries.values());
        Set<Class<?>> typeOwners = discovered.stream()
            .filter(c -> !libraryOwners.contains(c))
            .collect(Collectors.toCollection(LinkedHashSet::new));

        // Topo-sort types so parents come before children.
        Map<Class<?>, Class<?>> derefParents = new HashMap<>();
        for (Class<?> c : typeOwners) {
            derefParents.put(c, findDerefParent(c, typeOwners));
        }
        List<Class<?>> sortedTypes = topoSort(typeOwners, derefParents);

        Generator gen = new Generator(meta, rustNames, typeOwners, derefParents, libraries, events);
        String source = gen.generate(sortedTypes);

        Path output = Path.of(args[0]);
        Files.createDirectories(output.getParent());
        Files.writeString(output, source);
        System.out.printf(
            "Generated Rust API: %d libraries, %d events, %d types%n",
            libraries.size(), events.size(), sortedTypes.size()
        );
    }

    private static boolean isCandidateName(String className) {
        if (!className.startsWith("xyz.wagyourtail.jsmacros.")) return false;
        return !className.contains(".mixin.")
            && !className.contains(".fabric.")
            && !className.contains(".doclet.");
    }

    private static boolean isPublicApiPackage(String className) {
        if (className.contains(".mixin.")
            || className.contains(".fabric.")
            || className.contains(".doclet.")
            || className.contains(".client.access.")
            || className.contains(".client.gui.")
            || className.contains(".client.util.")
            || className.contains(".client.profiling.")
            || className.contains(".client.tick.")
            || className.contains(".core.threads.")
            || className.contains(".core.extensions.")
            || className.contains(".core.helper.")) {
            return false;
        }
        return !className.equals("xyz.wagyourtail.jsmacros.client.JsMacros")
            && !className.equals("xyz.wagyourtail.jsmacros.client.JsMacrosClient")
            && !className.equals("xyz.wagyourtail.jsmacros.core.Core")
            && !className.equals("xyz.wagyourtail.jsmacros.core.language.BaseLanguage")
            && !className.equals("xyz.wagyourtail.jsmacros.core.language.BaseWrappedException")
            && !className.equals("xyz.wagyourtail.jsmacros.core.language.BaseWrappedException$SourceLocation")
            && !className.equals("xyz.wagyourtail.jsmacros.core.library.Library")
            && !className.equals("xyz.wagyourtail.jsmacros.core.library.LibraryRegistry");
    }

    private static boolean isLoadablePublic(Class<?> c) {
        try {
            if (c.isPrimitive() || c.isArray() || c.isAnonymousClass() || c.isLocalClass() || c.isSynthetic()) {
                return false;
            }
            if (c.getCanonicalName() == null) return false;
            for (Class<?> cur = c; cur != null; cur = cur.getEnclosingClass()) {
                if (!Modifier.isPublic(cur.getModifiers())) return false;
            }
            String name = c.getName();
            if (!name.startsWith("xyz.wagyourtail.jsmacros.")) return false;
            return c.isAnnotationPresent(Event.class)
                || c.isAnnotationPresent(Library.class)
                || isPublicApiPackage(name);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Set<Class<?>> discoverClosure(List<Class<?>> seeds) {
        Set<Class<?>> visited = new LinkedHashSet<>();
        Deque<Class<?>> queue = new ArrayDeque<>();
        for (Class<?> seed : seeds) {
            enqueueClass(seed, visited, queue);
        }
        while (!queue.isEmpty()) {
            Class<?> c = queue.removeFirst();
            try {
                enqueueType(c.getGenericSuperclass(), visited, queue);
                for (Type iface : c.getGenericInterfaces()) {
                    enqueueType(iface, visited, queue);
                }
                for (Field f : c.getFields()) {
                    if (Modifier.isPublic(f.getModifiers()) && !f.isSynthetic()) {
                        enqueueType(f.getGenericType(), visited, queue);
                    }
                }
                for (Method m : c.getMethods()) {
                    if (m.getDeclaringClass() == Object.class || m.isSynthetic() || m.isBridge()) continue;
                    enqueueType(m.getGenericReturnType(), visited, queue);
                    for (Type param : m.getGenericParameterTypes()) {
                        enqueueType(param, visited, queue);
                    }
                }
                for (Constructor<?> ctor : c.getConstructors()) {
                    if (ctor.isSynthetic()) continue;
                    for (Type param : ctor.getGenericParameterTypes()) {
                        enqueueType(param, visited, queue);
                    }
                }
            } catch (Throwable ignored) {
                // Skip types whose unreferenced signatures point to absent optional classes.
            }
        }
        return visited;
    }

    private static void enqueueClass(Class<?> c, Set<Class<?>> visited, Deque<Class<?>> queue) {
        if (c == null) return;
        while (c.isArray()) c = c.getComponentType();
        if (!isLoadablePublic(c)) return;
        if (visited.add(c)) {
            queue.addLast(c);
        }
    }

    private static void enqueueType(Type t, Set<Class<?>> visited, Deque<Class<?>> queue) {
        switch (t) {
            case null -> {}
            case Class<?> c -> enqueueClass(c, visited, queue);
            case ParameterizedType pt -> {
                enqueueType(pt.getRawType(), visited, queue);
                for (Type arg : pt.getActualTypeArguments()) {
                    enqueueType(arg, visited, queue);
                }
            }
            case WildcardType wt -> {
                for (Type upper : wt.getUpperBounds()) enqueueType(upper, visited, queue);
            }
            case TypeVariable<?> tv -> {
                for (Type bound : tv.getBounds()) enqueueType(bound, visited, queue);
            }
            case GenericArrayType gat -> enqueueType(gat.getGenericComponentType(), visited, queue);
            default -> {}
        }
    }

    private static Map<Class<?>, String> assignRustNames(Set<Class<?>> classes) {
        Map<Class<?>, String> names = new HashMap<>();
        Set<String> used = new HashSet<>();
        List<Class<?>> topLevel = classes.stream()
            .filter(c -> c.getEnclosingClass() == null)
            .sorted(Comparator.comparing(Class::getName))
            .toList();
        for (Class<?> c : topLevel) {
            String candidate = validTypeIdent(c.getSimpleName());
            if (!used.add(candidate)) {
                candidate = validTypeIdent(lastPkgPascal(c) + c.getSimpleName());
                int idx = 2;
                while (!used.add(candidate)) {
                    candidate = validTypeIdent(lastPkgPascal(c) + c.getSimpleName() + idx++);
                }
            }
            names.put(c, candidate);
        }
        List<Class<?>> nested = classes.stream()
            .filter(c -> c.getEnclosingClass() != null)
            .sorted(Comparator.comparingInt(GenerateApi::nestingDepth).thenComparing(Class::getName))
            .toList();
        for (Class<?> c : nested) {
            String enclosing = names.get(c.getEnclosingClass());
            if (enclosing == null) {
                enclosing = validTypeIdent(c.getEnclosingClass().getSimpleName());
            }
            String base = validTypeIdent(enclosing + c.getSimpleName());
            String candidate = base;
            if (!used.add(candidate)) {
                candidate = validTypeIdent(lastPkgPascal(c) + base);
                int idx = 2;
                while (!used.add(candidate)) {
                    candidate = validTypeIdent(lastPkgPascal(c) + base + idx++);
                }
            }
            names.put(c, candidate);
        }
        return names;
    }

    private static int nestingDepth(Class<?> c) {
        int depth = 0;
        for (Class<?> cur = c.getEnclosingClass(); cur != null; cur = cur.getEnclosingClass()) depth++;
        return depth;
    }

    private static String lastPkgPascal(Class<?> c) {
        String pkg = c.getPackageName();
        int dot = pkg.lastIndexOf('.');
        String last = dot >= 0 ? pkg.substring(dot + 1) : pkg;
        if (last.isEmpty()) return "Api";
        return Character.toUpperCase(last.charAt(0)) + last.substring(1);
    }

    private static String validTypeIdent(String raw) {
        if (raw.isEmpty()) return "Type";
        if (Character.isDigit(raw.charAt(0))) return "_" + raw;
        return raw;
    }

    private static Class<?> findDerefParent(Class<?> c, Set<Class<?>> typeOwners) {
        if (c.isInterface()) return null;
        for (Class<?> sup = c.getSuperclass(); sup != null; sup = sup.getSuperclass()) {
            if (typeOwners.contains(sup)) return sup;
        }
        return null;
    }

    private static List<Class<?>> topoSort(Set<Class<?>> types, Map<Class<?>, Class<?>> parents) {
        List<Class<?>> result = new ArrayList<>(types.size());
        Set<Class<?>> visited = new HashSet<>();
        List<Class<?>> ordered = types.stream().sorted(Comparator.comparing(Class::getName)).toList();
        for (Class<?> c : ordered) {
            visitTopo(c, parents, visited, result);
        }
        return result;
    }

    private static void visitTopo(
        Class<?> c,
        Map<Class<?>, Class<?>> parents,
        Set<Class<?>> visited,
        List<Class<?>> out
    ) {
        if (!visited.add(c)) return;
        Class<?> parent = parents.get(c);
        if (parent != null) visitTopo(parent, parents, visited, out);
        out.add(c);
    }

    static String snake(String name) {
        if (name.isEmpty()) return "_";
        String converted = name.replace("[]", "Array")
            .replace('$', '_')
            .replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
            .replaceAll("([a-z])([A-Z])", "$1_$2")
            .replaceAll("([0-9])([A-Z][a-z])", "$1_$2")
            .toLowerCase(Locale.ROOT);
        if (!converted.isEmpty() && Character.isDigit(converted.charAt(0))) {
            converted = "_" + converted;
        }
        return converted;
    }

    static String safeIdent(String ident) {
        if (ident.isEmpty()) return "_";
        ident = ident.replace('$', '_');
        if (Character.isDigit(ident.charAt(0))) ident = "_" + ident;
        if (PATH_KEYWORDS.contains(ident)) return ident + "_";
        if (RUST_KEYWORDS.contains(ident)) return "r#" + ident;
        return ident;
    }

    private static final class BytecodeMeta {
        private final Set<String> nullableFields = new HashSet<>();
        private final Set<String> nullableMethods = new HashSet<>();
        private final Set<String> nullableParams = new HashSet<>();
        private final Map<String, List<String>> paramNames = new HashMap<>();

        void scan(byte[] bytes) {
            ClassModel model;
            try {
                model = ClassFile.of().parse(bytes);
            } catch (Throwable ignored) {
                return;
            }
            String owner = model.thisClass().asInternalName().replace('/', '.');
            for (FieldModel fm : model.fields()) {
                String fname = fm.fieldName().stringValue();
                if (hasNullable(fm.findAttribute(Attributes.runtimeInvisibleAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasNullable(fm.findAttribute(Attributes.runtimeVisibleAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasEmptyTypeNullable(fm.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasEmptyTypeNullable(fm.findAttribute(Attributes.runtimeVisibleTypeAnnotations()).map(a -> a.annotations()).orElse(List.of()))) {
                    nullableFields.add(owner + "#" + fname);
                }
            }
            for (MethodModel mm : model.methods()) {
                String mname = mm.methodName().stringValue();
                String mdesc = mm.methodType().stringValue();
                String key = owner + "#" + mname + mdesc;
                if (hasNullable(mm.findAttribute(Attributes.runtimeInvisibleAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasNullable(mm.findAttribute(Attributes.runtimeVisibleAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasEmptyTypeNullable(mm.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()).map(a -> a.annotations()).orElse(List.of()))
                    || hasEmptyTypeNullable(mm.findAttribute(Attributes.runtimeVisibleTypeAnnotations()).map(a -> a.annotations()).orElse(List.of()))) {
                    nullableMethods.add(key);
                }
                scanParamNullable(key, mm);
                scanParamNames(key, mm);
            }
        }

        private void scanParamNullable(String key, MethodModel mm) {
            mm.findAttribute(Attributes.runtimeInvisibleParameterAnnotations()).ifPresent(attr -> {
                var params = attr.parameterAnnotations();
                for (int i = 0; i < params.size(); i++) {
                    if (hasNullable(params.get(i))) nullableParams.add(key + "#" + i);
                }
            });
            mm.findAttribute(Attributes.runtimeVisibleParameterAnnotations()).ifPresent(attr -> {
                var params = attr.parameterAnnotations();
                for (int i = 0; i < params.size(); i++) {
                    if (hasNullable(params.get(i))) nullableParams.add(key + "#" + i);
                }
            });
            mm.findAttribute(Attributes.runtimeInvisibleTypeAnnotations()).ifPresent(attr ->
                scanParamTypeNullable(key, attr.annotations()));
            mm.findAttribute(Attributes.runtimeVisibleTypeAnnotations()).ifPresent(attr ->
                scanParamTypeNullable(key, attr.annotations()));
        }

        private void scanParamTypeNullable(String key, List<TypeAnnotation> annotations) {
            for (TypeAnnotation ta : annotations) {
                if (isNullableAnnotation(ta.annotation())
                    && ta.targetInfo() instanceof TypeAnnotation.FormalParameterTarget fpt) {
                    nullableParams.add(key + "#" + fpt.formalParameterIndex());
                }
            }
        }

        private void scanParamNames(String key, MethodModel mm) {
            MethodTypeDesc mtd = mm.methodTypeSymbol();
            int count = mtd.parameterCount();
            if (count == 0) return;

            String[] names = new String[count];
            mm.findAttribute(Attributes.methodParameters()).ifPresent(attr -> {
                List<MethodParameterInfo> list = attr.parameters();
                for (int i = 0; i < Math.min(count, list.size()); i++) {
                    var nameOpt = list.get(i).name();
                    if (nameOpt.isPresent()) names[i] = nameOpt.get().stringValue();
                }
            });
            mm.findAttribute(Attributes.code()).ifPresent(code ->
                code.findAttribute(Attributes.localVariableTable()).ifPresent(lvt -> {
                    boolean isStatic = mm.flags().has(AccessFlag.STATIC);
                    int slot = isStatic ? 0 : 1;
                    for (int i = 0; i < count; i++) {
                        if (names[i] == null) {
                            final int targetSlot = slot;
                            LocalVariableInfo best = null;
                            for (LocalVariableInfo info : lvt.localVariables()) {
                                if (info.slot() == targetSlot) {
                                    if (best == null || info.startPc() < best.startPc()) best = info;
                                }
                            }
                            if (best != null) {
                                String s = best.name().stringValue();
                                if (!"this".equals(s)) names[i] = s;
                            }
                        }
                        String desc = mtd.parameterType(i).descriptorString();
                        slot += ("J".equals(desc) || "D".equals(desc)) ? 2 : 1;
                    }
                })
            );
            List<String> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) list.add(names[i]);
            paramNames.put(key, list);
        }

        private static boolean hasNullable(List<Annotation> annotations) {
            for (Annotation a : annotations) {
                if (isNullableAnnotation(a)) return true;
            }
            return false;
        }

        private static boolean hasEmptyTypeNullable(List<TypeAnnotation> annotations) {
            for (TypeAnnotation ta : annotations) {
                if (isNullableAnnotation(ta.annotation()) && ta.targetInfo() instanceof TypeAnnotation.EmptyTarget) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isNullableAnnotation(Annotation a) {
            return a.classSymbol().descriptorString().endsWith("/Nullable;");
        }

        boolean isFieldNullable(Field f) {
            return nullableFields.contains(f.getDeclaringClass().getName() + "#" + f.getName());
        }

        boolean isReturnNullable(Method m) {
            return nullableMethods.contains(methodKey(m));
        }

        boolean isParamNullable(Executable e, int idx) {
            return nullableParams.contains(execKey(e) + "#" + idx);
        }

        List<String> getParamNames(Executable e) {
            return paramNames.getOrDefault(execKey(e), List.of());
        }

        private static String methodKey(Method m) {
            return m.getDeclaringClass().getName() + "#" + m.getName() + methodDescriptor(m);
        }

        private static String execKey(Executable e) {
            String name = e instanceof Constructor<?> ? "<init>" : e.getName();
            return e.getDeclaringClass().getName() + "#" + name + execDescriptor(e);
        }

        private static String methodDescriptor(Method m) {
            return execDescriptor(m.getParameterTypes(), m.getReturnType());
        }

        private static String execDescriptor(Executable e) {
            Class<?> ret = e instanceof Method m ? m.getReturnType() : void.class;
            return execDescriptor(e.getParameterTypes(), ret);
        }

        private static String execDescriptor(Class<?>[] params, Class<?> ret) {
            StringBuilder sb = new StringBuilder("(");
            for (Class<?> p : params) sb.append(p.descriptorString());
            sb.append(")").append(ret.descriptorString());
            return sb.toString();
        }
    }

    private enum Kind {
        VOID, BOOL, I32, I64, F32, F64, CHAR, STRING, BYTES, LIST, MAP, CALLBACK, WRAPPER, VALUE
    }

    private record RustType(
        Kind kind,
        boolean nullable,
        Class<?> javaClass,
        String rustName,
        String collectionKind,
        String arrayComponent,
        RustType elem1,
        RustType elem2,
        List<RustType> cbArgs,
        RustType cbRet
    ) {
        static RustType simple(Kind kind, boolean nullable, Class<?> javaClass) {
            return new RustType(kind, nullable, javaClass, null, null, null, null, null, List.of(), null);
        }

        static RustType wrapper(Class<?> c, String name, boolean nullable) {
            return new RustType(Kind.WRAPPER, nullable, c, name, null, null, null, null, List.of(), null);
        }

        static RustType list(String collectionKind, String arrayComponent, RustType elem, boolean nullable) {
            return new RustType(Kind.LIST, nullable, null, null, collectionKind, arrayComponent, elem, null, List.of(), null);
        }

        static RustType map(RustType k, RustType v, boolean nullable) {
            return new RustType(Kind.MAP, nullable, null, null, null, null, k, v, List.of(), null);
        }

        static RustType callback(List<RustType> args, RustType ret, boolean nullable) {
            return new RustType(Kind.CALLBACK, nullable, null, null, null, null, null, null, args, ret);
        }

        RustType withNullable(boolean isNullable) {
            return new RustType(kind, isNullable, javaClass, rustName, collectionKind, arrayComponent, elem1, elem2, cbArgs, cbRet);
        }

        String returnRustType() {
            String core = switch (kind) {
                case VOID -> "()";
                case BOOL -> "bool";
                case I32 -> "i32";
                case I64 -> "i64";
                case F32, F64 -> "f64";
                case CHAR -> "char";
                case STRING -> "String";
                case BYTES -> "Vec<u8>";
                case LIST -> "Vec<" + elem1.nonNullReturnType() + ">";
                case MAP -> elem1.isHashableKey()
                    ? "std::collections::HashMap<" + elem1.nonNullReturnType() + ", " + elem2.nonNullReturnType() + ">"
                    : "Vec<(" + elem1.nonNullReturnType() + ", " + elem2.nonNullReturnType() + ")>";
                case WRAPPER -> "crate::types::" + rustName;
                case CALLBACK, VALUE -> "crate::Value";
            };
            if (!nullable || kind == Kind.VOID || kind == Kind.VALUE || kind == Kind.CALLBACK) return core;
            return "Option<" + core + ">";
        }

        String nonNullReturnType() {
            return withNullable(false).returnRustType();
        }

        boolean isHashableKey() {
            return switch (kind) {
                case STRING, I32, I64, BOOL, CHAR -> true;
                default -> false;
            };
        }

        String listElementTarget() {
            return switch (kind) {
                case BOOL -> "bool";
                case I32 -> "i32";
                case I64 -> "i64";
                case F32, F64 -> "f64";
                case CHAR -> "char";
                case STRING -> "String";
                case WRAPPER -> "crate::types::" + rustName;
                default -> "crate::Value";
            };
        }

        String paramRustType() {
            if (nullable) {
                return switch (kind) {
                    case BOOL -> "impl crate::NullableArg<bool>";
                    case I32 -> "impl crate::NullableArg<i32>";
                    case I64 -> "impl crate::NullableArg<i64>";
                    case F32, F64 -> "impl crate::NullableArg<f64>";
                    case CHAR -> "impl crate::NullableArg<char>";
                    case STRING -> "impl crate::NullableArg<String>";
                    case BYTES -> "impl crate::NullableArg<Vec<u8>>";
                    case LIST -> "impl crate::IntoJavaList<" + elem1.listElementTarget() + ">";
                    case MAP -> "impl crate::IntoJavaMap<" + elem1.listElementTarget() + ", " + elem2.listElementTarget() + ">";
                    case WRAPPER -> "impl crate::NullableArg<crate::types::" + rustName + ">";
                    case CALLBACK -> callbackParamType();
                    case VOID, VALUE -> "impl Into<crate::Value>";
                };
            }
            return switch (kind) {
                case BOOL -> "bool";
                case I32 -> "i32";
                case I64 -> "i64";
                case F32, F64 -> "f64";
                case CHAR -> "char";
                case STRING -> "impl AsRef<str>";
                case BYTES -> "impl AsRef<[u8]>";
                case LIST -> "impl crate::IntoJavaList<" + elem1.listElementTarget() + ">";
                case MAP -> "impl crate::IntoJavaMap<" + elem1.listElementTarget() + ", " + elem2.listElementTarget() + ">";
                case WRAPPER -> "impl Into<crate::types::" + rustName + ">";
                case CALLBACK -> callbackParamType();
                case VOID, VALUE -> "impl Into<crate::Value>";
            };
        }

        private String callbackParamType() {
            String argsStr = cbArgs.stream().map(RustType::callbackArgRustType).collect(Collectors.joining(", "));
            String retStr = cbRet == null || cbRet.kind == Kind.VOID ? "" : " -> " + cbRet.returnRustType();
            return "impl Fn(" + argsStr + ")" + retStr + " + Send + Sync + 'static";
        }

        String callbackArgRustType() {
            return switch (kind) {
                case BOOL -> "bool";
                case I32 -> "i32";
                case I64 -> "i64";
                case F32, F64 -> "f64";
                case CHAR -> "char";
                case STRING -> "String";
                case BYTES -> "Vec<u8>";
                case WRAPPER -> "crate::types::" + rustName;
                default -> "crate::Value";
            };
        }

        String shortKey() {
            return switch (kind) {
                case VOID -> "void";
                case BOOL -> "bool";
                case I32 -> "i32";
                case I64 -> "i64";
                case F32 -> "f32";
                case F64 -> "f64";
                case CHAR -> "char";
                case STRING -> "str";
                case BYTES -> "bytes";
                case LIST -> "list_" + elem1.shortKey();
                case MAP -> "map";
                case CALLBACK -> "fn";
                case WRAPPER -> snake(rustName);
                case VALUE -> "val";
            };
        }

        String sigKey() {
            return (nullable ? "?" : "") + kind + ":" + (rustName == null ? "" : rustName)
                + (elem1 == null ? "" : "[" + elem1.sigKey() + (elem2 == null ? "" : "," + elem2.sigKey()) + "]")
                + (cbArgs.isEmpty() ? "" : "(" + cbArgs.stream().map(RustType::sigKey).collect(Collectors.joining(",")) + "->" + (cbRet == null ? "V" : cbRet.sigKey()) + ")");
        }
    }

    private record ParamSpec(
        String rawName,
        String ident,
        RustType type,
        boolean varArgs,
        boolean mergedText,
        boolean mergedValue,
        String javaTypeName
    ) {
        String rustParamType() {
            if (varArgs) {
                RustType elem = type.elem1();
                return "impl crate::IntoVarArgs<" + (elem == null ? "crate::Value" : elem.listElementTarget()) + ">";
            }
            if (mergedText) return "impl crate::IntoText";
            if (mergedValue) return "impl Into<crate::Value>";
            return type.paramRustType();
        }

        String sigKey() {
            return (varArgs ? "..." : "") + (mergedText ? "IntoText" : (mergedValue ? "IntoValue" : type.sigKey()));
        }
    }

    private record MethodVariant(
        Executable executable,
        String javaName,
        boolean isStatic,
        boolean isConstructor,
        List<ParamSpec> params,
        RustType retType,
        String exactSignature,
        boolean hasCheckedException,
        boolean merged
    ) {
        boolean isSynchronousCallbackHost() {
            return "waitForEvent".equals(javaName);
        }

        String sigKey() {
            return (isStatic ? "S:" : "I:") + params.stream().map(ParamSpec::sigKey).collect(Collectors.joining(","))
                + "->" + retType.sigKey();
        }
    }

    private record EmittedEntry(
        String rustName,
        MethodVariant variant
    ) {}

    private static final class Generator {
        private final BytecodeMeta meta;
        private final Map<Class<?>, String> rustNames;
        private final Set<Class<?>> typeOwners;
        private final Map<Class<?>, Class<?>> derefParents;
        private final Map<String, Class<?>> libraries;
        private final Map<String, Class<?>> events;
        private final Map<Class<?>, Set<String>> emittedSignaturesByType = new HashMap<>();

        Generator(
            BytecodeMeta meta,
            Map<Class<?>, String> rustNames,
            Set<Class<?>> typeOwners,
            Map<Class<?>, Class<?>> derefParents,
            Map<String, Class<?>> libraries,
            Map<String, Class<?>> events
        ) {
            this.meta = meta;
            this.rustNames = rustNames;
            this.typeOwners = typeOwners;
            this.derefParents = derefParents;
            this.libraries = libraries;
            this.events = events;
        }

        String generate(List<Class<?>> sortedTypes) {
            StringBuilder out = new StringBuilder();
            out.append("// Generated by GenerateApi.java\n\n");
            out.append("pub mod types {\n");
            out.append("    use crate::{AsValue, FromValue};\n\n");
            for (Class<?> type : sortedTypes) {
                emitType(out, type);
            }
            out.append("}\n\n");

            out.append("pub mod libraries {\n");
            out.append("    use crate::FromValue;\n\n");
            for (var entry : libraries.entrySet()) {
                emitLibrary(out, entry.getKey(), entry.getValue());
            }
            out.append("}\n\n");

            out.append("pub mod events {\n");
            out.append("    use crate::{AsValue, FromValue, TypedEvent};\n\n");
            for (var entry : events.entrySet()) {
                emitEvent(out, entry.getKey(), entry.getValue());
            }
            out.append("}\n");
            return out.toString();
        }

        private void emitType(StringBuilder out, Class<?> c) {
            String name = rustNames.get(c);
            Class<?> parent = derefParents.get(c);
            String parentType = parent == null ? "crate::JavaWrapperBase" : rustNames.get(parent);
            out.append("    crate::define_java_wrapper!(")
                .append(name).append(", ").append(parentType).append(", \"")
                .append(escapeString(c.getName())).append("\");\n");

            Set<Class<?>> ancestors = collectAncestors(c);
            for (Class<?> sup : ancestors) {
                String supName = rustNames.get(sup);
                if (supName == null || supName.equals(name)) continue;
                out.append("    impl From<").append(name).append("> for ").append(supName).append(" {\n")
                    .append("        fn from(v: ").append(name).append(") -> Self { Self::wrap(v.into()) }\n")
                    .append("    }\n")
                    .append("    impl From<&").append(name).append("> for ").append(supName).append(" {\n")
                    .append("        fn from(v: &").append(name).append(") -> Self { Self::wrap(v.as_value().clone()) }\n")
                    .append("    }\n");
            }

            Set<String> parentEmitted = new HashSet<>();
            for (Class<?> cur = parent; cur != null; cur = derefParents.get(cur)) {
                parentEmitted.addAll(emittedSignaturesByType.getOrDefault(cur, Set.of()));
            }
            Set<String> ownSignatures = new HashSet<>();

            Map<TypeVariable<?>, Type> tvMap = buildTypeVarMap(c);
            List<Method> methods = eligibleMethods(c, null);
            List<EmittedEntry> methodEntries = planMethods(c, methods, tvMap, false);

            Set<String> usedRustNames = new HashSet<>();
            usedRustNames.add("wrap");

            out.append("    impl ").append(name).append(" {\n");

            // Constructors
            if (!Modifier.isAbstract(c.getModifiers()) && !c.isInterface() && !c.isEnum()) {
                List<Executable> ctors = Arrays.stream(c.getConstructors())
                    .filter(ctor -> Modifier.isPublic(ctor.getModifiers()) && !ctor.isSynthetic())
                    .sorted(Comparator.comparingInt(Executable::getParameterCount).thenComparing(Executable::toString))
                    .map(ctor -> (Executable) ctor)
                    .toList();
                if (!ctors.isEmpty()) {
                    List<EmittedEntry> ctorEntries = planExecutables(c, ctors, tvMap, true, usedRustNames);
                    for (EmittedEntry entry : ctorEntries) {
                        usedRustNames.add(entry.rustName());
                        emitMethodImpl(out, entry, null, c.getName(), "        ");
                    }
                }
            }

            // Methods
            for (EmittedEntry entry : methodEntries) {
                usedRustNames.add(entry.rustName());
                if (entry.variant().hasCheckedException()) {
                    usedRustNames.add("try_" + rawNameWithoutRawPrefix(entry.rustName()));
                }
            }
            for (EmittedEntry entry : methodEntries) {
                String sig = entry.rustName() + "::" + entry.variant().sigKey();
                ownSignatures.add(sig);
                if (parentEmitted.contains(sig)) continue;
                emitMethodImpl(out, entry, null, c.getName(), "        ");
            }

            // Public fields declared on c (inherited fields are reached via Deref parent unless parent is outside types)
            List<Field> fields = collectPublicFields(c, parent);
            for (Field f : fields) {
                if (f.isAnnotationPresent(Deprecated.class)) continue;
                boolean isStatic = Modifier.isStatic(f.getModifiers());
                boolean isFinal = Modifier.isFinal(f.getModifiers());
                Type resolved = resolveType(f.getGenericType(), tvMap);
                boolean nullable = meta.isFieldNullable(f);
                RustType fieldType = mapType(resolved, nullable, false);
                String rawGetter = snake(f.getName());
                String getterName = safeIdent(rawGetter);
                if (usedRustNames.add(getterName)) {
                    emitFieldGetter(out, c.getName(), f.getName(), getterName, isStatic, fieldType);
                }
                if (!isFinal) {
                    String setterName = safeIdent("set_" + rawGetter);
                    if (usedRustNames.add(setterName)) {
                        RustType paramType = mapType(resolved, nullable, true);
                        emitFieldSetter(out, c.getName(), f.getName(), setterName, isStatic, paramType);
                    }
                }
            }

            if (c.getName().equals("xyz.wagyourtail.jsmacros.client.api.helper.world.entity.EntityHelper")
                && !usedRustNames.contains("name_string")) {
                out.append("        pub fn name_string(&self) -> String {\n")
                    .append("            self.get_name().get_string()\n")
                    .append("        }\n");
            }

            out.append("    }\n\n");
            emittedSignaturesByType.put(c, ownSignatures);
        }

        private void emitLibrary(StringBuilder out, String libraryName, Class<?> owner) {
            boolean isJsMacros = "JsMacros".equals(libraryName);
            String structExpr = isJsMacros ? "crate::JsMacros" : libraryName;
            if (!isJsMacros) {
                out.append("    pub struct ").append(libraryName).append(";\n");
            }
            out.append("    impl From<").append(structExpr).append("> for crate::Value {\n")
                .append("        fn from(_: ").append(structExpr).append(") -> Self { crate::Java::root(\"").append(escapeString(libraryName)).append("\") }\n")
                .append("    }\n")
                .append("    impl From<&").append(structExpr).append("> for crate::Value {\n")
                .append("        fn from(_: &").append(structExpr).append(") -> Self { crate::Java::root(\"").append(escapeString(libraryName)).append("\") }\n")
                .append("    }\n");

            Set<String> skipMethods = isJsMacros ? Set.of("on", "once", "off") : Set.of();
            Map<TypeVariable<?>, Type> tvMap = buildTypeVarMap(owner);
            List<Method> methods = eligibleMethods(owner, skipMethods);
            List<EmittedEntry> entries = planMethods(owner, methods, tvMap, true);

            out.append("    impl ").append(structExpr).append(" {\n");
            for (EmittedEntry entry : entries) {
                emitMethodImpl(out, entry, libraryName, owner.getName(), "        ");
            }
            if ("Client".equals(libraryName)) {
                out.append("        pub fn wait_ticks(ticks: i32) {\n")
                    .append("            crate::Java::root(\"Client\").call_exact(\"waitTick\", \"int\", &[ticks.into()]);\n")
                    .append("        }\n")
                    .append("        pub fn run_on_main_thread_wait(watchdog_ms: i64, action: impl Fn() + Send + Sync + 'static) {\n")
                    .append("            struct Guard(Option<crate::Listener>);\n")
                    .append("            impl Drop for Guard {\n")
                    .append("                fn drop(&mut self) { if let Some(l) = self.0.take() { l.off(); } }\n")
                    .append("            }\n")
                    .append("            let (cb, listener) = crate::JsMacros::wrap(move |_| { action(); crate::Value::Null });\n")
                    .append("            let _guard = Guard(Some(listener));\n")
                    .append("            crate::Java::root(\"Client\").call_exact(\"runOnMainThread\", \"xyz.wagyourtail.jsmacros.core.MethodWrapper,boolean,long\", &[cb, true.into(), watchdog_ms.into()]);\n")
                    .append("        }\n");
            }
            out.append("    }\n\n");
        }

        private void emitEvent(StringBuilder out, String eventName, Class<?> eventClass) {
            String structName = validTypeIdent(eventName);
            String targetType = "crate::types::" + rustNames.get(eventClass);
            Event ann = eventClass.getAnnotation(Event.class);
            boolean cancellable = ann != null && ann.cancellable();

            out.append("    crate::define_java_wrapper!(")
                .append(structName).append(", ").append(targetType).append(", \"")
                .append(escapeString(eventClass.getName())).append("\");\n");

            Set<Class<?>> ancestors = new LinkedHashSet<>(collectAncestors(eventClass));
            ancestors.add(eventClass);
            for (Class<?> sup : ancestors) {
                String supName = rustNames.get(sup);
                if (supName == null) continue;
                out.append("    impl From<").append(structName).append("> for crate::types::").append(supName).append(" {\n")
                    .append("        fn from(v: ").append(structName).append(") -> Self { Self::wrap(v.into()) }\n")
                    .append("    }\n")
                    .append("    impl From<&").append(structName).append("> for crate::types::").append(supName).append(" {\n")
                    .append("        fn from(v: &").append(structName).append(") -> Self { Self::wrap(v.as_value().clone()) }\n")
                    .append("    }\n");
            }

            out.append("    impl crate::TypedEvent for ").append(structName).append(" {\n")
                .append("        const NAME: &'static str = \"").append(escapeString(eventName)).append("\";\n")
                .append("        const JAVA_CLASS: &'static str = \"").append(escapeString(eventClass.getName())).append("\";\n")
                .append("        const CANCELLABLE: bool = ").append(cancellable).append(";\n")
                .append("    }\n");

            if (ann != null && ann.filterer() != EventFilterer.class && rustNames.containsKey(ann.filterer())) {
                String filtererType = "crate::types::" + rustNames.get(ann.filterer());
                out.append("    impl ").append(structName).append(" {\n")
                    .append("        pub fn filterer() -> ").append(filtererType).append(" {\n")
                    .append("            ").append(filtererType).append("::from_value(crate::JsMacros::create_event_filterer(Self::NAME).into(), \"").append(escapeString(eventName)).append("::filterer\")\n")
                    .append("        }\n")
                    .append("    }\n");
            }
            out.append("\n");
        }

        private List<Method> eligibleMethods(Class<?> owner, Set<String> skipNames) {
            return Arrays.stream(owner.getMethods())
                .filter(m -> {
                    if (m.getDeclaringClass() == Object.class || m.isSynthetic() || m.isBridge()) return false;
                    if (OBJECT_METHOD_NAMES.contains(m.getName())) return false;
                    if (m.getName().equals("getClass") && m.getParameterCount() == 0) return false;
                    if (skipNames != null && skipNames.contains(m.getName())) return false;
                    return Modifier.isPublic(m.getDeclaringClass().getModifiers()) || hasPublicDeclaration(owner, m);
                })
                .sorted(Comparator.comparing(Method::getName)
                    .thenComparingInt(Method::getParameterCount)
                    .thenComparing(Method::toString))
                .toList();
        }

        private static boolean hasPublicDeclaration(Class<?> owner, Method m) {
            for (Class<?> iface : owner.getInterfaces()) {
                if (Modifier.isPublic(iface.getModifiers())) {
                    try {
                        iface.getMethod(m.getName(), m.getParameterTypes());
                        return true;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
                if (hasPublicDeclaration(iface, m)) return true;
            }
            for (Class<?> sup = owner.getSuperclass(); sup != null; sup = sup.getSuperclass()) {
                if (Modifier.isPublic(sup.getModifiers())) {
                    try {
                        sup.getMethod(m.getName(), m.getParameterTypes());
                        return true;
                    } catch (NoSuchMethodException ignored) {
                    }
                }
            }
            return false;
        }

        private List<Field> collectPublicFields(Class<?> c, Class<?> derefParent) {
            List<Field> fields = new ArrayList<>();
            for (Field f : c.getFields()) {
                if (!Modifier.isPublic(f.getModifiers()) || f.isSynthetic()) continue;
                Class<?> dc = f.getDeclaringClass();
                if (derefParent != null && dc.isAssignableFrom(derefParent) && typeOwners.contains(dc)) {
                    continue;
                }
                fields.add(f);
            }
            fields.sort(Comparator.comparing(Field::getName));
            return fields;
        }

        private List<EmittedEntry> planMethods(
            Class<?> owner,
            List<Method> methods,
            Map<TypeVariable<?>, Type> tvMap,
            boolean treatAllStatic
        ) {
            Set<String> usedNames = new HashSet<>();
            if (!treatAllStatic) usedNames.add("wrap");
            if ("Client".equals(libraries.entrySet().stream().filter(e -> e.getValue() == owner).map(Map.Entry::getKey).findFirst().orElse(null))) {
                usedNames.add("wait_ticks");
                usedNames.add("run_on_main_thread_wait");
            }
            if (libraries.get("JsMacros") == owner) {
                usedNames.addAll(List.of(
                    "on", "once", "on_joined", "once_joined",
                    "on_event", "once_event", "on_event_joined", "once_event_joined",
                    "on_filtered", "wait_for", "wait_for_joined", "wait_for_matching",
                    "wait_for_matching_joined", "off", "wrap", "callback", "run"
                ));
            }

            List<Executable> execs = new ArrayList<>(methods);
            return planExecutables(owner, execs, tvMap, false, usedNames);
        }

        private List<EmittedEntry> planExecutables(
            Class<?> owner,
            List<Executable> executables,
            Map<TypeVariable<?>, Type> tvMap,
            boolean constructors,
            Set<String> usedNames
        ) {
            // Group by (javaName, isStatic).
            record GroupKey(String name, boolean isStatic) implements Comparable<GroupKey> {
                @Override
                public int compareTo(GroupKey o) {
                    int c = name.compareTo(o.name);
                    return c != 0 ? c : Boolean.compare(isStatic, o.isStatic);
                }
            }

            Map<GroupKey, List<Executable>> groups = new TreeMap<>();
            for (Executable e : executables) {
                boolean isStatic = !constructors && Modifier.isStatic(e.getModifiers());
                String gName = constructors ? "new" : e.getName();
                groups.computeIfAbsent(new GroupKey(gName, isStatic), ignored -> new ArrayList<>()).add(e);
            }

            List<EmittedEntry> planned = new ArrayList<>();
            for (var entry : groups.entrySet()) {
                String javaName = entry.getKey().name();
                boolean isStatic = entry.getKey().isStatic();
                List<MethodVariant> variants = new ArrayList<>();
                for (Executable e : entry.getValue()) {
                    variants.add(buildVariant(e, javaName, isStatic, constructors, tvMap));
                }
                List<MethodVariant> mergedVariants = mergeSameArityVariants(variants);
                mergedVariants.sort(Comparator.comparingInt((MethodVariant v) -> v.params().size())
                    .thenComparing(v -> !v.merged())
                    .thenComparing(MethodVariant::exactSignature));

                MethodVariant primary = mergedVariants.getFirst();
                String baseRaw = constructors ? "new" : snake(javaName);
                for (int i = 0; i < mergedVariants.size(); i++) {
                    MethodVariant v = mergedVariants.get(i);
                    String chosen = pickMethodName(baseRaw, primary, v, i, usedNames);
                    usedNames.add(chosen);
                    planned.add(new EmittedEntry(chosen, v));
                }
            }
            return planned;
        }

        private MethodVariant buildVariant(
            Executable e,
            String javaName,
            boolean isStatic,
            boolean isConstructor,
            Map<TypeVariable<?>, Type> tvMap
        ) {
            Type[] rawParams = e.getGenericParameterTypes();
            Class<?>[] erasedParams = e.getParameterTypes();
            List<String> names = meta.getParamNames(e);
            List<ParamSpec> params = new ArrayList<>(rawParams.length);
            Set<String> usedParamIdents = new HashSet<>();
            for (int i = 0; i < rawParams.length; i++) {
                String rawName = i < names.size() && names.get(i) != null ? names.get(i) : ("a" + i);
                String paramSnake = snake(rawName);
                String ident = safeIdent(paramSnake);
                while (!usedParamIdents.add(ident)) {
                    paramSnake = paramSnake + "_" + i;
                    ident = safeIdent(paramSnake);
                }
                Type resolved = resolveType(rawParams[i], tvMap);
                boolean nullable = meta.isParamNullable(e, i);
                boolean varArgs = e.isVarArgs() && i == rawParams.length - 1;
                RustType mapped = mapType(resolved, nullable && !varArgs, true);
                if (varArgs && mapped.kind() != Kind.LIST) {
                    RustType comp = mapType(erasedParams[i].getComponentType(), false, true);
                    mapped = RustType.list("ARRAY", erasedParams[i].getComponentType().getTypeName(), comp, false);
                }
                params.add(new ParamSpec(paramSnake, ident, mapped, varArgs, false, false, erasedParams[i].getTypeName()));
            }
            RustType retType;
            if (isConstructor) {
                retType = RustType.wrapper(e.getDeclaringClass(), rustNames.get(e.getDeclaringClass()), false);
            } else {
                Method m = (Method) e;
                Type resolvedRet = resolveType(m.getGenericReturnType(), tvMap);
                boolean retNullable = meta.isReturnNullable(m);
                retType = mapType(resolvedRet, retNullable, false);
            }
            String exactSig = Arrays.stream(erasedParams).map(Class::getTypeName).collect(Collectors.joining(","));
            boolean hasChecked = false;
            for (Class<?> ex : e.getExceptionTypes()) {
                if (Exception.class.isAssignableFrom(ex)
                    && !RuntimeException.class.isAssignableFrom(ex)
                    && ex != InterruptedException.class) {
                    hasChecked = true;
                    break;
                }
            }
            return new MethodVariant(e, javaName, isStatic, isConstructor, params, retType, exactSig, hasChecked, false);
        }

        private List<MethodVariant> mergeSameArityVariants(List<MethodVariant> variants) {
            record BucketKey(int arity, boolean varArgs, String retKey) {}
            Map<BucketKey, List<MethodVariant>> buckets = new LinkedHashMap<>();
            for (MethodVariant v : variants) {
                BucketKey key = new BucketKey(
                    v.params().size(),
                    !v.params().isEmpty() && v.params().getLast().varArgs(),
                    v.retType().sigKey()
                );
                buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(v);
            }
            List<MethodVariant> out = new ArrayList<>();
            for (List<MethodVariant> bucket : buckets.values()) {
                if (bucket.size() == 1 || bucket.getFirst().params().isEmpty()) {
                    out.addAll(bucket);
                    continue;
                }
                MethodVariant merged = tryMergeBucket(bucket);
                if (merged != null) {
                    out.add(merged);
                } else {
                    out.addAll(bucket);
                }
            }
            return out;
        }

        private MethodVariant tryMergeBucket(List<MethodVariant> bucket) {
            int arity = bucket.getFirst().params().size();
            List<ParamSpec> mergedParams = new ArrayList<>(arity);
            for (int i = 0; i < arity; i++) {
                ParamSpec first = bucket.getFirst().params().get(i);
                boolean allSame = true;
                boolean anyCallback = first.type().kind() == Kind.CALLBACK;
                boolean anyVarArgs = first.varArgs();
                boolean anyBytes = first.type().kind() == Kind.BYTES;
                boolean anyCollection = first.type().kind() == Kind.LIST || first.type().kind() == Kind.MAP;
                boolean allTextOrString = isStringOrText(first.type());

                for (int j = 1; j < bucket.size(); j++) {
                    ParamSpec other = bucket.get(j).params().get(i);
                    if (!first.sigKey().equals(other.sigKey())) allSame = false;
                    if (other.type().kind() == Kind.CALLBACK) anyCallback = true;
                    if (other.varArgs()) anyVarArgs = true;
                    if (other.type().kind() == Kind.BYTES) anyBytes = true;
                    if (other.type().kind() == Kind.LIST || other.type().kind() == Kind.MAP) anyCollection = true;
                    if (!isStringOrText(other.type())) allTextOrString = false;
                }
                if (allSame) {
                    mergedParams.add(first);
                } else if (anyCallback || anyVarArgs || anyBytes || anyCollection) {
                    return null;
                } else if (allTextOrString) {
                    mergedParams.add(new ParamSpec(
                        first.rawName(), first.ident(), first.type(), false, true, false, first.javaTypeName()
                    ));
                } else {
                    mergedParams.add(new ParamSpec(
                        first.rawName(), first.ident(), first.type(), false, false, true, first.javaTypeName()
                    ));
                }
            }
            MethodVariant first = bucket.getFirst();
            boolean anyChecked = bucket.stream().anyMatch(MethodVariant::hasCheckedException);
            return new MethodVariant(
                first.executable(), first.javaName(), first.isStatic(), first.isConstructor(),
                mergedParams, first.retType(), "*", anyChecked, true
            );
        }

        private static boolean isStringOrText(RustType t) {
            if (t.kind() == Kind.STRING) return true;
            return t.kind() == Kind.WRAPPER && "TextHelper".equals(t.rustName());
        }

        private String pickMethodName(
            String baseRaw,
            MethodVariant primary,
            MethodVariant current,
            int indexInGroup,
            Set<String> usedNames
        ) {
            if (indexInGroup == 0 && !usedNames.contains(safeIdent(baseRaw))) {
                return safeIdent(baseRaw);
            }
            List<ParamSpec> params = current.params();
            boolean sharesPrefix = params.size() > primary.params().size() && sharesPrefixTypes(primary.params(), params);
            int start = sharesPrefix ? primary.params().size() : 0;

            if (start < params.size()) {
                List<String> extraNames = params.subList(start, params.size()).stream()
                    .map(ParamSpec::rawName)
                    .toList();
                if (extraNames.stream().noneMatch(Generator::isSyntheticParamName)) {
                    String candidate = safeIdent(baseRaw + "_with_" + String.join("_", extraNames));
                    if (!usedNames.contains(candidate)) return candidate;
                }
            }
            if (!params.isEmpty()) {
                String byTypes = safeIdent(baseRaw + "_with_" + params.stream()
                    .map(p -> p.type().shortKey())
                    .collect(Collectors.joining("_")));
                if (!usedNames.contains(byTypes)) return byTypes;

                String byJava = safeIdent(baseRaw + "_with_" + params.stream()
                    .map(p -> snake(simpleTypeName(p.javaTypeName())))
                    .collect(Collectors.joining("_")));
                if (!usedNames.contains(byJava)) return byJava;
            }
            int n = 2;
            while (true) {
                String numbered = safeIdent(baseRaw + "_" + n++);
                if (!usedNames.contains(numbered)) return numbered;
            }
        }

        private static boolean sharesPrefixTypes(List<ParamSpec> prefix, List<ParamSpec> full) {
            for (int i = 0; i < prefix.size(); i++) {
                if (!prefix.get(i).sigKey().equals(full.get(i).sigKey())) return false;
            }
            return true;
        }

        private static boolean isSyntheticParamName(String name) {
            return name.matches("a\\d+|arg\\d+|var\\d+|p\\d+");
        }

        private static String simpleTypeName(String javaTypeName) {
            int dot = javaTypeName.lastIndexOf('.');
            String s = dot >= 0 ? javaTypeName.substring(dot + 1) : javaTypeName;
            return s.replace('$', '_');
        }

        private void emitMethodImpl(
            StringBuilder out,
            EmittedEntry entry,
            String libraryName,
            String ownerJavaClass,
            String indent
        ) {
            MethodVariant v = entry.variant();
            emitSingleMethod(out, entry.rustName(), v, libraryName, ownerJavaClass, indent, false);
            if (v.hasCheckedException()) {
                String tryName = safeIdent("try_" + rawNameWithoutRawPrefix(entry.rustName()));
                emitSingleMethod(out, tryName, v, libraryName, ownerJavaClass, indent, true);
            }
        }

        private void emitSingleMethod(
            StringBuilder out,
            String rustName,
            MethodVariant v,
            String libraryName,
            String ownerJavaClass,
            String indent,
            boolean isTry
        ) {
            StringBuilder sig = new StringBuilder();
            sig.append(indent).append("pub fn ").append(rustName).append("(");
            boolean hasSelf = libraryName == null && !v.isStatic() && !v.isConstructor();
            if (hasSelf) sig.append("&self");
            for (int i = 0; i < v.params().size(); i++) {
                if (hasSelf || i > 0) sig.append(", ");
                ParamSpec p = v.params().get(i);
                sig.append(p.ident()).append(": ").append(p.rustParamType());
            }
            sig.append(")");
            String retStr = v.retType().returnRustType();
            if (isTry) {
                sig.append(" -> Result<").append(retStr).append(", String>");
            } else if (!"()".equals(retStr)) {
                sig.append(" -> ").append(retStr);
            }
            out.append(sig).append(" {\n");

            String bodyIndent = indent + "    ";
            boolean guardListeners = v.isSynchronousCallbackHost() && hasCallbackParam(v);
            if (guardListeners) {
                out.append(bodyIndent).append("struct __Guard(Vec<crate::Listener>);\n")
                    .append(bodyIndent).append("impl Drop for __Guard {\n")
                    .append(bodyIndent).append("    fn drop(&mut self) { for l in self.0.drain(..) { l.off(); } }\n")
                    .append(bodyIndent).append("}\n")
                    .append(bodyIndent).append("let mut __listeners = __Guard(Vec::new());\n");
            }

            List<String> argExprs = new ArrayList<>(v.params().size());
            for (ParamSpec p : v.params()) {
                argExprs.add(convertArgExpr(out, bodyIndent, p, guardListeners));
            }

            String targetExpr;
            if (v.isConstructor()) {
                targetExpr = "crate::Java::class(\"" + escapeString(ownerJavaClass) + "\")";
            } else if (libraryName != null && v.isStatic()) {
                targetExpr = "crate::Java::class(\"" + escapeString(ownerJavaClass) + "\")";
            } else if (libraryName != null) {
                targetExpr = "crate::Java::root(\"" + escapeString(libraryName) + "\")";
            } else if (v.isStatic()) {
                targetExpr = "crate::Java::class(\"" + escapeString(ownerJavaClass) + "\")";
            } else {
                targetExpr = "self.as_value()";
            }

            String callFn;
            if (v.isConstructor()) {
                callFn = v.merged() ? "try_new" : "try_new_exact";
            } else if (v.isStatic()) {
                callFn = v.merged() ? "try_call_static" : "try_call_static_exact";
            } else {
                callFn = v.merged() ? "try_call" : "try_call_exact";
            }

            StringBuilder invoke = new StringBuilder();
            invoke.append(targetExpr).append(".").append(callFn).append("(");
            if (!v.isConstructor()) {
                invoke.append("\"").append(escapeString(v.javaName())).append("\", ");
            }
            if (!v.merged()) {
                invoke.append("\"").append(escapeString(v.exactSignature())).append("\", ");
            }
            invoke.append("&[").append(String.join(", ", argExprs)).append("])");

            String decodeExpr = decodeReturnExpr("__val", v.retType(), rustName);
            if (isTry) {
                out.append(bodyIndent).append("let __val = ").append(invoke).append("?;\n");
                out.append(bodyIndent).append(decodeTryReturnExpr("__val", v.retType())).append("\n");
            } else {
                out.append(bodyIndent).append("let __val = ").append(invoke)
                    .append(".unwrap_or_else(|e| panic!(\"JsMacros ").append(escapeString(rustName)).append(": {e}\"));\n");
                if (!"()".equals(retStr)) {
                    out.append(bodyIndent).append(decodeExpr).append("\n");
                }
            }
            out.append(indent).append("}\n");
        }

        private static boolean hasCallbackParam(MethodVariant v) {
            return v.params().stream().anyMatch(p -> p.type().kind() == Kind.CALLBACK);
        }

        private String convertArgExpr(StringBuilder out, String indent, ParamSpec p, boolean guardListeners) {
            String ident = p.ident();
            if (p.varArgs()) {
                String comp = p.type().arrayComponent() != null ? p.type().arrayComponent() : "java.lang.Object";
                return "crate::Java::array(\"" + escapeString(comp) + "\", crate::IntoVarArgs::into_varargs_vec(" + ident + "))";
            }
            if (p.mergedText()) {
                return "crate::IntoText::into_text_value(" + ident + ")";
            }
            if (p.mergedValue()) {
                return ident + ".into()";
            }
            RustType t = p.type();
            if (t.nullable() && t.kind() != Kind.LIST && t.kind() != Kind.MAP && t.kind() != Kind.CALLBACK && t.kind() != Kind.VALUE) {
                return "crate::NullableArg::into_nullable_value(" + ident + ")";
            }
            return switch (t.kind()) {
                case BOOL -> "crate::Value::Bool(" + ident + ")";
                case I32 -> "crate::Value::Int(" + ident + ")";
                case I64 -> "crate::Value::Long(" + ident + ")";
                case F32 -> "crate::Value::Float(" + ident + " as f32)";
                case F64 -> "crate::Value::Double(" + ident + ")";
                case CHAR -> "crate::Value::from(" + ident + ")";
                case STRING -> "crate::Value::from(" + ident + ".as_ref())";
                case BYTES -> "crate::Java::bytes(" + ident + ".as_ref())";
                case WRAPPER -> "<crate::Value as From<crate::types::" + t.rustName() + ">>::from(" + ident + ".into())";
                case VALUE, VOID -> ident + ".into()";
                case LIST -> {
                    String kindExpr = switch (t.collectionKind()) {
                        case "SET" -> "crate::CollectionKind::Set";
                        case "ARRAY" -> "crate::CollectionKind::Array(\"" + escapeString(t.arrayComponent()) + "\")";
                        default -> "crate::CollectionKind::List";
                    };
                    yield "crate::IntoJavaList::into_java_collection(" + ident + ", " + kindExpr + ")";
                }
                case MAP -> "crate::IntoJavaMap::into_java_map(" + ident + ")";
                case CALLBACK -> emitCallbackArgConversion(out, indent, ident, t, guardListeners);
            };
        }

        private String emitCallbackArgConversion(
            StringBuilder out,
            String indent,
            String ident,
            RustType t,
            boolean guardListeners
        ) {
            String tmpVar = "__cb_" + rawNameWithoutRawPrefix(ident);
            StringBuilder closure = new StringBuilder();
            closure.append("move |__args| {\n");
            List<String> callArgs = new ArrayList<>();
            for (int i = 0; i < t.cbArgs().size(); i++) {
                RustType argType = t.cbArgs().get(i);
                String rawExpr = "__args.get(" + i + ").cloned().unwrap_or(crate::Value::Null)";
                if (argType.kind() == Kind.VALUE) {
                    callArgs.add(rawExpr);
                } else {
                    callArgs.add("<" + argType.callbackArgRustType() + " as crate::FromValue>::from_value(" + rawExpr + ", \"callback arg\")");
                }
            }
            String invoke = ident + "(" + String.join(", ", callArgs) + ")";
            RustType ret = t.cbRet();
            if (ret == null || ret.kind() == Kind.VOID) {
                closure.append(indent).append("    ").append(invoke).append(";\n")
                    .append(indent).append("    crate::Value::Null\n");
            } else {
                String retVal = "__ret";
                closure.append(indent).append("    let ").append(retVal).append(" = ").append(invoke).append(";\n")
                    .append(indent).append("    ").append(encodeReturnFromCallback(retVal, ret)).append("\n");
            }
            closure.append(indent).append("}");
            if (guardListeners) {
                out.append(indent).append("let (").append(tmpVar).append(", ").append(tmpVar).append("_l) = crate::JsMacros::wrap(").append(closure).append(");\n")
                    .append(indent).append("__listeners.0.push(").append(tmpVar).append("_l);\n");
                return tmpVar;
            }
            return "crate::JsMacros::callback(" + closure + ")";
        }

        private static String encodeReturnFromCallback(String var, RustType t) {
            if (t.nullable() && t.kind() != Kind.VALUE) {
                RustType inner = t.withNullable(false);
                return "match " + var + " { Some(v) => " + encodeReturnFromCallback("v", inner) + ", None => crate::Value::Null }";
            }
            return switch (t.kind()) {
                case F32 -> "crate::Value::Float(" + var + " as f32)";
                case BYTES -> "crate::Java::bytes(&" + var + ")";
                default -> var + ".into()";
            };
        }

        private void emitFieldGetter(
            StringBuilder out,
            String ownerJavaClass,
            String javaField,
            String getterName,
            boolean isStatic,
            RustType fieldType
        ) {
            String retStr = fieldType.returnRustType();
            out.append("        pub fn ").append(getterName).append("(");
            if (!isStatic) out.append("&self");
            out.append(") -> ").append(retStr).append(" {\n");
            String recv = isStatic
                ? "crate::Java::class(\"" + escapeString(ownerJavaClass) + "\").get_static(\"" + escapeString(javaField) + "\")"
                : "self.as_value().get(\"" + escapeString(javaField) + "\")";
            out.append("            let __val = ").append(recv).append(";\n")
                .append("            ").append(decodeReturnExpr("__val", fieldType, getterName)).append("\n")
                .append("        }\n");
        }

        private void emitFieldSetter(
            StringBuilder out,
            String ownerJavaClass,
            String javaField,
            String setterName,
            boolean isStatic,
            RustType paramType
        ) {
            out.append("        pub fn ").append(setterName).append("(");
            if (!isStatic) out.append("&self, ");
            out.append("value: ").append(paramType.paramRustType()).append(") {\n");
            ParamSpec p = new ParamSpec("value", "value", paramType, false, false, false, "");
            String valExpr = convertArgExpr(out, "            ", p, false);
            if (isStatic) {
                out.append("            crate::Java::class(\"").append(escapeString(ownerJavaClass))
                    .append("\").set_static(\"").append(escapeString(javaField)).append("\", ").append(valExpr).append(");\n");
            } else {
                out.append("            self.as_value().set(\"").append(escapeString(javaField))
                    .append("\", ").append(valExpr).append(");\n");
            }
            out.append("        }\n");
        }

        private static String decodeReturnExpr(String var, RustType t, String ctx) {
            if (t.kind() == Kind.VOID || t.kind() == Kind.VALUE || t.kind() == Kind.CALLBACK) {
                return var;
            }
            if (t.kind() == Kind.BYTES) {
                if (t.nullable()) {
                    return var + ".to_bytes()";
                }
                return var + ".to_bytes().unwrap_or_else(|| panic!(\"JsMacros " + escapeString(ctx) + ": expected byte[], got null\"))";
            }
            if (t.kind() == Kind.MAP && !t.elem1().isHashableKey()) {
                String kType = t.elem1().nonNullReturnType();
                String vType = t.elem2().nonNullReturnType();
                if (t.nullable()) {
                    return "if " + var + ".is_null() { None } else { Some(" + var + ".to_pairs_of::<" + kType + ", " + vType + ">()) }";
                }
                return var + ".to_pairs_of::<" + kType + ", " + vType + ">()";
            }
            String target = t.returnRustType();
            return "<" + target + " as FromValue>::from_value(" + var + ", \"" + escapeString(ctx) + "\")";
        }

        private static String decodeTryReturnExpr(String var, RustType t) {
            if (t.kind() == Kind.VOID) return "Ok(())";
            if (t.kind() == Kind.VALUE || t.kind() == Kind.CALLBACK) return "Ok(" + var + ")";
            if (t.kind() == Kind.BYTES) {
                if (t.nullable()) return var + ".try_to_bytes()";
                return var + ".try_to_bytes()?.ok_or_else(|| \"expected byte[], got null\".to_owned())";
            }
            if (t.kind() == Kind.MAP && !t.elem1().isHashableKey()) {
                String kType = t.elem1().nonNullReturnType();
                String vType = t.elem2().nonNullReturnType();
                if (t.nullable()) {
                    return "if " + var + ".is_null() { Ok(None) } else { " + var + ".try_to_pairs_of::<" + kType + ", " + vType + ">().map(Some) }";
                }
                return var + ".try_to_pairs_of::<" + kType + ", " + vType + ">()";
            }
            String target = t.returnRustType();
            return "<" + target + " as FromValue>::try_from_value(" + var + ")";
        }

        private static String rawNameWithoutRawPrefix(String name) {
            return name.startsWith("r#") ? name.substring(2) : name;
        }

        private Set<Class<?>> collectAncestors(Class<?> c) {
            Set<Class<?>> out = new LinkedHashSet<>();
            Deque<Class<?>> q = new ArrayDeque<>();
            if (c.getSuperclass() != null) q.add(c.getSuperclass());
            q.addAll(Arrays.asList(c.getInterfaces()));
            while (!q.isEmpty()) {
                Class<?> cur = q.removeFirst();
                if (typeOwners.contains(cur) && out.add(cur)) {
                    if (cur.getSuperclass() != null) q.add(cur.getSuperclass());
                    q.addAll(Arrays.asList(cur.getInterfaces()));
                }
            }
            return out;
        }

        private static Map<TypeVariable<?>, Type> buildTypeVarMap(Class<?> c) {
            Map<TypeVariable<?>, Type> map = new HashMap<>();
            Deque<Type> q = new ArrayDeque<>();
            if (c.getGenericSuperclass() != null) q.add(c.getGenericSuperclass());
            q.addAll(Arrays.asList(c.getGenericInterfaces()));
            Set<Class<?>> seen = new HashSet<>();
            while (!q.isEmpty()) {
                Type t = q.removeFirst();
                Class<?> raw = rawClass(t);
                if (raw == null || !seen.add(raw)) continue;
                if (t instanceof ParameterizedType pt) {
                    TypeVariable<?>[] tvs = raw.getTypeParameters();
                    Type[] actuals = pt.getActualTypeArguments();
                    for (int i = 0; i < Math.min(tvs.length, actuals.length); i++) {
                        map.put(tvs[i], resolveType(actuals[i], map));
                    }
                }
                if (raw.getGenericSuperclass() != null) q.add(raw.getGenericSuperclass());
                q.addAll(Arrays.asList(raw.getGenericInterfaces()));
            }
            return map;
        }

        private static Type resolveType(Type type, Map<TypeVariable<?>, Type> map) {
            return resolveType(type, map, new HashSet<>());
        }

        private static Type resolveType(Type type, Map<TypeVariable<?>, Type> map, Set<TypeVariable<?>> visiting) {
            if (type instanceof TypeVariable<?> tv) {
                Type mapped = map.get(tv);
                if (mapped != null && mapped != tv && visiting.add(tv)) {
                    Type res = resolveType(mapped, map, visiting);
                    visiting.remove(tv);
                    return res;
                }
                Type[] bounds = tv.getBounds();
                return bounds.length > 0 ? bounds[0] : Object.class;
            }
            if (type instanceof ParameterizedType pt) {
                Type[] args = pt.getActualTypeArguments();
                Type[] resolved = new Type[args.length];
                boolean changed = false;
                for (int i = 0; i < args.length; i++) {
                    resolved[i] = resolveType(args[i], map, visiting);
                    if (resolved[i] != args[i]) changed = true;
                }
                if (!changed) return pt;
                return new ParameterizedType() {
                    @Override public Type[] getActualTypeArguments() { return resolved; }
                    @Override public Type getRawType() { return pt.getRawType(); }
                    @Override public Type getOwnerType() { return pt.getOwnerType(); }
                };
            }
            return type;
        }

        private static Class<?> rawClass(Type type) {
            return switch (type) {
                case Class<?> c -> c;
                case ParameterizedType pt -> rawClass(pt.getRawType());
                default -> null;
            };
        }

        private RustType mapType(Type type, boolean nullable, boolean forParam) {
            if (type instanceof WildcardType wt) {
                Type[] upper = wt.getUpperBounds();
                if (upper.length == 0 || upper[0] == Object.class) {
                    return RustType.simple(Kind.VALUE, false, Object.class);
                }
                return mapType(upper[0], nullable, forParam);
            }
            if (type instanceof GenericArrayType gat) {
                RustType elem = normalizeListElement(mapType(gat.getGenericComponentType(), false, forParam));
                Class<?> rawComp = rawClass(gat.getGenericComponentType());
                String compName = rawComp != null ? rawComp.getTypeName() : "java.lang.Object";
                return RustType.list("ARRAY", compName, elem, nullable);
            }
            Class<?> raw = rawClass(type);
            if (raw == null) return RustType.simple(Kind.VALUE, false, Object.class);

            if (raw == void.class || raw == Void.class) return RustType.simple(Kind.VOID, false, raw);
            if (raw == boolean.class) return RustType.simple(Kind.BOOL, false, raw);
            if (raw == Boolean.class) return RustType.simple(Kind.BOOL, nullable || !forParam, raw);
            if (raw == byte.class || raw == short.class || raw == int.class) return RustType.simple(Kind.I32, false, raw);
            if (raw == Byte.class || raw == Short.class || raw == Integer.class) {
                return RustType.simple(Kind.I32, nullable || !forParam, raw);
            }
            if (raw == long.class) return RustType.simple(Kind.I64, false, raw);
            if (raw == Long.class) return RustType.simple(Kind.I64, nullable || !forParam, raw);
            if (raw == float.class) return RustType.simple(Kind.F32, false, raw);
            if (raw == Float.class) return RustType.simple(Kind.F32, nullable || !forParam, raw);
            if (raw == double.class) return RustType.simple(Kind.F64, false, raw);
            if (raw == Double.class) return RustType.simple(Kind.F64, nullable || !forParam, raw);
            if (raw == char.class) return RustType.simple(Kind.CHAR, false, raw);
            if (raw == Character.class) return RustType.simple(Kind.CHAR, nullable || !forParam, raw);
            if (raw == String.class || raw == CharSequence.class) return RustType.simple(Kind.STRING, nullable, raw);
            if (raw == byte[].class) return RustType.simple(Kind.BYTES, nullable, raw);

            if (raw.isArray()) {
                RustType elem = mapType(raw.getComponentType(), false, forParam);
                elem = normalizeListElement(elem);
                return RustType.list("ARRAY", raw.getComponentType().getTypeName(), elem, nullable);
            }
            if (Collection.class.isAssignableFrom(raw) || Iterable.class == raw) {
                Type elemType = (type instanceof ParameterizedType pt && pt.getActualTypeArguments().length >= 1)
                    ? pt.getActualTypeArguments()[0]
                    : Object.class;
                RustType elem = normalizeListElement(mapType(elemType, false, forParam));
                String cKind = Set.class.isAssignableFrom(raw) ? "SET" : "LIST";
                return RustType.list(cKind, null, elem, nullable);
            }
            if (Map.class.isAssignableFrom(raw)) {
                Type keyType = Object.class;
                Type valType = Object.class;
                if (type instanceof ParameterizedType pt && pt.getActualTypeArguments().length >= 2) {
                    keyType = pt.getActualTypeArguments()[0];
                    valType = pt.getActualTypeArguments()[1];
                }
                RustType k = normalizeMapElement(mapType(keyType, false, forParam));
                RustType v = normalizeMapElement(mapType(valType, false, forParam));
                return RustType.map(k, v, nullable);
            }
            if (MethodWrapper.class.isAssignableFrom(raw) && forParam) {
                return mapMethodWrapper(type, nullable);
            }
            if (typeOwners.contains(raw)) {
                return RustType.wrapper(raw, rustNames.get(raw), nullable);
            }
            return RustType.simple(Kind.VALUE, false, raw);
        }

        private RustType mapMethodWrapper(Type type, boolean nullable) {
            if (!(type instanceof ParameterizedType pt) || pt.getActualTypeArguments().length < 3) {
                return RustType.callback(List.of(), RustType.simple(Kind.VOID, false, void.class), nullable);
            }
            Type tArg = pt.getActualTypeArguments()[0];
            Type uArg = pt.getActualTypeArguments()[1];
            Type rArg = pt.getActualTypeArguments()[2];

            boolean tWild = isUnboundedWildcard(tArg);
            boolean uWild = isUnboundedWildcard(uArg);
            boolean tObj = tArg == Object.class;
            boolean uObj = uArg == Object.class;
            boolean rConcrete = !isUnboundedWildcard(rArg) && rArg != Object.class && rArg != Void.class && rArg != void.class;

            List<RustType> cbArgs = new ArrayList<>();
            if (!uWild && !uObj) {
                cbArgs.add(normalizeCallbackArg(mapType(tArg, false, false)));
                cbArgs.add(normalizeCallbackArg(mapType(uArg, false, false)));
            } else if (!tWild && !tObj) {
                cbArgs.add(normalizeCallbackArg(mapType(tArg, false, false)));
            } else if (tObj && uWild && rConcrete) {
                // Covers IScreen.cyclicButtonBuilder(MethodWrapper<Object, ?, TextHelper, ?>)
                cbArgs.add(RustType.simple(Kind.VALUE, false, Object.class));
            }

            RustType cbRet = rConcrete ? normalizeCallbackRet(mapType(rArg, false, true))
                : RustType.simple(Kind.VOID, false, void.class);
            return RustType.callback(cbArgs, cbRet, nullable);
        }

        private static boolean isUnboundedWildcard(Type t) {
            if (!(t instanceof WildcardType wt)) return false;
            Type[] upper = wt.getUpperBounds();
            return upper.length == 0 || upper[0] == Object.class;
        }

        private static RustType normalizeListElement(RustType t) {
            return switch (t.kind()) {
                case BOOL, I32, I64, F32, F64, CHAR, STRING, WRAPPER -> t.withNullable(false);
                default -> RustType.simple(Kind.VALUE, false, Object.class);
            };
        }

        private static RustType normalizeMapElement(RustType t) {
            return switch (t.kind()) {
                case BOOL, I32, I64, F32, F64, CHAR, STRING, WRAPPER -> t.withNullable(false);
                default -> RustType.simple(Kind.VALUE, false, Object.class);
            };
        }

        private static RustType normalizeCallbackArg(RustType t) {
            return switch (t.kind()) {
                case BOOL, I32, I64, F32, F64, CHAR, STRING, BYTES, WRAPPER -> t.withNullable(false);
                default -> RustType.simple(Kind.VALUE, false, Object.class);
            };
        }

        private static RustType normalizeCallbackRet(RustType t) {
            return switch (t.kind()) {
                case BOOL, I32, I64, F32, F64, CHAR, STRING, BYTES, WRAPPER -> t.withNullable(false);
                default -> RustType.simple(Kind.VALUE, false, Object.class);
            };
        }

        private static String escapeString(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"");
        }
    }
}
