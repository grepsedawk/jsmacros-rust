// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import xyz.wagyourtail.jsmacros.core.library.Library;

public final class GenerateApi {
    public static void main(String[] args) throws Exception {
        var libraries = new TreeMap<String, Class<?>>();
        for (int i = 1; i < args.length; i++) {
            Path root = Path.of(args[i]);
            if (!Files.isDirectory(root)) continue;
            try (var paths = Files.walk(root)) {
                for (var path : paths.filter(p -> p.toString().endsWith(".class")).toList()) {
                    String bytes = Files.readString(path, StandardCharsets.ISO_8859_1);
                    if (!bytes.contains(Library.class.descriptorString())) continue;
                    String name = root.relativize(path).toString().replace(File.separatorChar, '.');
                    Class<?> type = Class.forName(name.substring(0, name.length() - 6), false, GenerateApi.class.getClassLoader());
                    Library library = type.getAnnotation(Library.class);
                    if (library != null && !Modifier.isAbstract(type.getModifiers()) && library.languages().length == 0) {
                        if (libraries.put(library.value(), type) != null) throw new IllegalStateException("Duplicate library " + name);
                    }
                }
            }
        }
        if (libraries.isEmpty()) throw new IllegalStateException("No JsMacros libraries found");
        var source = new StringBuilder("use crate::java::{Java, Value};\n");
        int total = 0;
        for (var entry : libraries.entrySet()) {
            String library = entry.getKey();
            Class<?> owner = entry.getValue();
            source.append("pub struct ").append(library).append(";\nimpl ").append(library).append(" {\n");
            var methods = Arrays.stream(owner.getMethods())
                    .filter(m -> m.getDeclaringClass() != Object.class && !m.isSynthetic() && !m.isBridge())
                    .sorted(Comparator.comparing(Method::getName).thenComparingInt(Method::getParameterCount)
                            .thenComparing(Method::toString)).toList();
            var names = new HashSet<String>();
            for (Method method : methods) {
                String name = snake(method.getName());
                if (!names.add(name)) {
                    name += "_with_" + Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName)
                            .map(GenerateApi::snake).collect(Collectors.joining("_"));
                    if (!names.add(name)) throw new IllegalArgumentException("Rust name collision: " + method);
                }
                if (name.equals("move")) name = "r#move";
                String signature = Arrays.stream(method.getParameterTypes()).map(Class::getTypeName).collect(Collectors.joining(","));
                boolean isStatic = Modifier.isStatic(method.getModifiers());
                String target = isStatic ? "Java::class(\"" + owner.getName() + "\").call_static_exact" : "Java::root(\"" + library + "\").call_exact";
                String params = IntStream.range(0, method.getParameterCount()).mapToObj(i -> "a" + i + ": impl Into<Value>").collect(Collectors.joining(", "));
                String values = IntStream.range(0, method.getParameterCount()).mapToObj(i -> "a" + i + ".into()").collect(Collectors.joining(", "));
                source.append("pub fn %s(%s) -> Value { %s(\"%s\", \"%s\", &[%s]) }\n"
                        .formatted(name, params, target, method.getName(), signature, values));
            }
            source.append("}\n");
            total += methods.size();
        }
        Path output = Path.of(args[0]);
        Files.createDirectories(output.getParent());
        Files.writeString(output, source);
        System.out.printf("Generated %d Rust bindings for %d libraries: %s%n", total, libraries.size(), libraries.keySet());
    }

    private static String snake(String name) {
        return name.replace("[]", "Array").replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
                .replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
