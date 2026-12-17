// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.BaseStream;

public final class JavaAccess {
    private static final HexFormat HEX = HexFormat.of();
    private final Map<String, ?> roots;
    private final ConcurrentHashMap<Long, Object> handles = new ConcurrentHashMap<>();
    private final AtomicLong nextHandle = new AtomicLong();

    public JavaAccess(Map<String, ?> roots) {
        this.roots = Collections.unmodifiableMap(new LinkedHashMap<>(roots));
    }

    public String encode(Object value) {
        if (value == null) return "n";
        if (value instanceof Boolean) return "b" + value;
        if (value instanceof Byte || value instanceof Short || value instanceof Integer) return "i" + value;
        if (value instanceof Long) return "j" + value;
        if (value instanceof Float) return "f" + value;
        if (value instanceof Double) return "d" + value;
        if (value instanceof String || value instanceof Character) return "s" + value;
        long id = nextHandle.incrementAndGet();
        if (id <= 0) throw new IllegalStateException("Java handle IDs exhausted");
        handles.put(id, value);
        return "h" + id;
    }

    public Object decode(String wire) {
        Objects.requireNonNull(wire, "wire");
        if (wire.isEmpty()) throw new IllegalArgumentException("Empty Java value");
        String value = wire.substring(1);
        return switch (wire.charAt(0)) {
            case 'n' -> {
                if (!value.isEmpty()) throw new IllegalArgumentException("Invalid null value: " + wire);
                yield null;
            }
            case 'b' -> switch (value) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("Invalid boolean value: " + wire);
            };
            case 'i' -> Integer.valueOf(value);
            case 'j' -> Long.valueOf(value);
            case 'f' -> Float.valueOf(value);
            case 'd' -> Double.valueOf(value);
            case 's' -> value;
            case 'h' -> {
                Object object = handles.get(Long.parseLong(value));
                if (object == null) throw new IllegalArgumentException("Unknown or released Java handle: " + value);
                yield object;
            }
            default -> throw new IllegalArgumentException("Unknown Java value tag: " + wire);
        };
    }

    public void release(long id) {
        handles.remove(id);
    }

    public String call(String method, String[] args) throws Exception {
        Objects.requireNonNull(args, "args");
        for (String arg : args) Objects.requireNonNull(arg, "argument");
        Object result;
        switch (method) {
            case "Java.root" -> {
                arity(method, args, 1, false);
                if (!roots.containsKey(args[0])) throw new IllegalArgumentException("Unknown Java root: " + args[0]);
                result = roots.get(args[0]);
            }
            case "Java.roots" -> {
                arity(method, args, 0, false);
                result = String.join("\n", roots.keySet());
            }
            case "Java.class" -> {
                arity(method, args, 1, false);
                result = type(args[0]);
            }
            case "Java.call", "Java.static" -> {
                arity(method, args, 3, true);
                boolean isStatic = method.equals("Java.static");
                Object receiver = decode(args[0]);
                Class<?> owner = isStatic ? classValue(receiver) : Objects.requireNonNull(receiver, "receiver").getClass();
                List<Method> methods = new ArrayList<>();
                for (Method candidate : owner.getMethods()) {
                    if (candidate.getName().equals(args[1]) && Modifier.isStatic(candidate.getModifiers()) == isStatic) {
                        Method accessible = publicMethod(owner, candidate);
                        if (accessible != null) addMethod(methods, accessible);
                    }
                }
                Match match = select(methods, args[2], values(args, 3));
                result = invoke((Method) match.executable(), isStatic ? null : receiver, match.arguments());
            }
            case "Java.new" -> {
                arity(method, args, 2, true);
                Class<?> owner = classValue(decode(args[0]));
                Match match = select(Arrays.asList(owner.getConstructors()), args[1], values(args, 2));
                try {
                    result = ((Constructor<?>) match.executable()).newInstance(match.arguments());
                } catch (InvocationTargetException e) {
                    throwCause(e);
                    throw new AssertionError();
                }
            }
            case "Java.get", "Java.set", "Java.getStatic", "Java.setStatic" -> {
                boolean write = method.equals("Java.set") || method.equals("Java.setStatic");
                boolean isStatic = method.endsWith("Static");
                arity(method, args, write ? 3 : 2, false);
                Object receiver = decode(args[0]);
                Class<?> owner = isStatic ? classValue(receiver) : Objects.requireNonNull(receiver, "receiver").getClass();
                Field field = owner.getField(args[1]);
                if (Modifier.isStatic(field.getModifiers()) != isStatic) {
                    throw new IllegalArgumentException("Wrong field access mode: " + args[1]);
                }
                if (write) {
                    field.set(isStatic ? null : receiver, convert(decode(args[2]), field.getType()).value());
                    result = null;
                } else {
                    result = field.get(isStatic ? null : receiver);
                }
            }
            case "Java.array" -> {
                arity(method, args, 1, true);
                Class<?> component = type(args[0]);
                result = Array.newInstance(component, args.length - 1);
                for (int i = 1; i < args.length; i++) {
                    Array.set(result, i - 1, convert(decode(args[i]), component).value());
                }
            }
            case "Java.length" -> {
                arity(method, args, 1, false);
                result = Array.getLength(decode(args[0]));
            }
            case "Java.at" -> {
                arity(method, args, 2, false);
                result = Array.get(decode(args[0]), Integer.parseInt(args[1]));
            }
            case "Java.put" -> {
                arity(method, args, 3, false);
                Object array = Objects.requireNonNull(decode(args[0]), "array");
                if (!array.getClass().isArray()) throw new IllegalArgumentException("Expected a Java array");
                Array.set(array, Integer.parseInt(args[1]), convert(decode(args[2]), array.getClass().getComponentType()).value());
                result = null;
            }
            case "Java.release" -> {
                for (String arg : args) release(Long.parseLong(arg));
                result = null;
            }
            case "Java.instanceof" -> {
                arity(method, args, 2, false);
                Object target = decode(args[0]);
                result = target != null && type(args[1]).isInstance(target);
            }
            case "Java.toList" -> {
                arity(method, args, 1, false);
                Object target = decode(args[0]);
                if (target == null) {
                    result = null;
                } else {
                    List<String> lines = new ArrayList<>();
                    if (target.getClass().isArray()) {
                        int length = Array.getLength(target);
                        for (int i = 0; i < length; i++) {
                            lines.add(hexWire(Array.get(target, i)));
                        }
                    } else if (target instanceof Iterable<?> iterable) {
                        for (Object element : iterable) {
                            lines.add(hexWire(element));
                        }
                    } else if (target instanceof Iterator<?> iterator) {
                        while (iterator.hasNext()) {
                            lines.add(hexWire(iterator.next()));
                        }
                    } else if (target instanceof BaseStream<?, ?> stream) {
                        Iterator<?> iterator = stream.iterator();
                        while (iterator.hasNext()) {
                            lines.add(hexWire(iterator.next()));
                        }
                    } else {
                        throw new IllegalArgumentException("Cannot convert " + target.getClass().getTypeName() + " to list");
                    }
                    result = String.join("\n", lines);
                }
            }
            case "Java.toMap" -> {
                arity(method, args, 1, false);
                Object target = decode(args[0]);
                if (target == null) {
                    result = null;
                } else if (target instanceof Map<?, ?> map) {
                    List<String> lines = new ArrayList<>(map.size());
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        lines.add(hexWire(entry.getKey()) + "\t" + hexWire(entry.getValue()));
                    }
                    result = String.join("\n", lines);
                } else {
                    throw new IllegalArgumentException("Cannot convert " + target.getClass().getTypeName() + " to map");
                }
            }
            case "Java.list" -> {
                List<Object> list = new ArrayList<>(args.length);
                for (String arg : args) list.add(decode(arg));
                result = list;
            }
            case "Java.setOf" -> {
                Set<Object> set = new LinkedHashSet<>(args.length);
                for (String arg : args) set.add(decode(arg));
                result = set;
            }
            case "Java.map" -> {
                if (args.length % 2 != 0) {
                    throw new IllegalArgumentException("Java.map expects an even number of arguments");
                }
                Map<Object, Object> map = new LinkedHashMap<>(args.length / 2);
                for (int i = 0; i < args.length; i += 2) {
                    map.put(decode(args[i]), decode(args[i + 1]));
                }
                result = map;
            }
            case "Java.bytes" -> {
                arity(method, args, 1, false);
                result = HEX.parseHex(args[0]);
            }
            case "Java.toBytes" -> {
                arity(method, args, 1, false);
                Object target = decode(args[0]);
                if (target == null) {
                    result = null;
                } else if (target instanceof byte[] bytes) {
                    result = HEX.formatHex(bytes);
                } else {
                    throw new IllegalArgumentException("Expected byte[], got " + target.getClass().getTypeName());
                }
            }
            case "Java.index" -> {
                arity(method, args, 2, false);
                Object receiver = Objects.requireNonNull(decode(args[0]), "receiver");
                Object key = decode(args[1]);
                if (receiver.getClass().isArray()) {
                    result = Array.get(receiver, ((Number) convert(key, int.class).value()).intValue());
                } else if (receiver instanceof List<?> list) {
                    result = list.get(((Number) convert(key, int.class).value()).intValue());
                } else if (receiver instanceof Map<?, ?> map) {
                    result = map.get(key);
                } else {
                    throw new IllegalArgumentException("Cannot index " + receiver.getClass().getTypeName());
                }
            }
            case "Java.setIndex" -> {
                arity(method, args, 3, false);
                Object receiver = Objects.requireNonNull(decode(args[0]), "receiver");
                Object key = decode(args[1]);
                Object val = decode(args[2]);
                if (receiver.getClass().isArray()) {
                    int idx = ((Number) convert(key, int.class).value()).intValue();
                    Array.set(receiver, idx, convert(val, receiver.getClass().getComponentType()).value());
                } else if (receiver instanceof List<?> list) {
                    @SuppressWarnings("unchecked")
                    List<Object> mutable = (List<Object>) list;
                    mutable.set(((Number) convert(key, int.class).value()).intValue(), val);
                } else if (receiver instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<Object, Object> mutable = (Map<Object, Object>) map;
                    mutable.put(key, val);
                } else {
                    throw new IllegalArgumentException("Cannot index-assign " + receiver.getClass().getTypeName());
                }
                result = null;
            }
            default -> throw new IllegalArgumentException("Unknown Java operation: " + method);
        }
        return encode(result);
    }

    private String hexWire(Object value) {
        return HEX.formatHex(encode(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void arity(String method, String[] args, int count, boolean minimum) {
        if (minimum ? args.length < count : args.length != count) {
            throw new IllegalArgumentException(method + " expects " + (minimum ? "at least " : "") + count + " arguments");
        }
    }

    private Object[] values(String[] args, int start) {
        Object[] values = new Object[args.length - start];
        for (int i = 0; i < values.length; i++) values[i] = decode(args[start + i]);
        return values;
    }

    private static Class<?> classValue(Object value) {
        if (value instanceof Class<?> type) return type;
        throw new IllegalArgumentException("Expected a Java Class handle");
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return switch (name) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "void" -> void.class;
            default -> name.endsWith("[]")
                    ? Array.newInstance(type(name.substring(0, name.length() - 2)), 0).getClass()
                    : Class.forName(name, true, JavaAccess.class.getClassLoader());
        };
    }

    private static void addMethod(List<Method> methods, Method method) {
        for (int i = 0; i < methods.size(); i++) {
            Method previous = methods.get(i);
            if (Arrays.equals(previous.getParameterTypes(), method.getParameterTypes())) {
                if ((previous.isBridge() && !method.isBridge())
                        || (previous.isBridge() == method.isBridge()
                        && previous.getReturnType().isAssignableFrom(method.getReturnType()))) {
                    methods.set(i, method);
                }
                return;
            }
        }
        methods.add(method);
    }

    private static Method publicMethod(Class<?> owner, Method method) {
        if (Modifier.isPublic(method.getDeclaringClass().getModifiers())) return method;
        for (Class<?> iface : owner.getInterfaces()) {
            try {
                Method found = publicMethod(iface, iface.getMethod(method.getName(), method.getParameterTypes()));
                if (found != null) return found;
            } catch (NoSuchMethodException ignored) {
            }
        }
        Class<?> parent = owner.getSuperclass();
        if (parent != null) {
            try {
                return publicMethod(parent, parent.getMethod(method.getName(), method.getParameterTypes()));
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Object invoke(Method method, Object receiver, Object[] args) throws Exception {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException e) {
            throwCause(e);
            throw new AssertionError();
        }
    }

    private static void throwCause(InvocationTargetException exception) throws Exception {
        Throwable cause = exception.getCause();
        if (cause instanceof Exception e) throw e;
        if (cause instanceof Error e) throw e;
        throw new RuntimeException(cause);
    }

    private record Conversion(Object value, int cost) {}
    private record Match(Executable executable, Object[] arguments, int cost, Class<?>[] effectiveTypes) {}

    private static Match select(List<? extends Executable> candidates, String signature, Object[] values)
            throws NoSuchMethodException {
        List<Match> matches = new ArrayList<>();
        for (Executable candidate : candidates) {
            Class<?>[] parameters = candidate.getParameterTypes();
            if (!signature.equals("*") && !signature.equals(String.join(",", Arrays.stream(parameters)
                    .map(Class::getTypeName).toList()))) continue;
            Match fixed = match(candidate, values, false);
            if (fixed != null) matches.add(fixed);
            else if (candidate.isVarArgs()) {
                Match expanded = match(candidate, values, true);
                if (expanded != null) matches.add(expanded);
            }
        }
        if (matches.isEmpty()) throw new NoSuchMethodException("No matching public overload for signature " + signature);
        int bestCost = matches.stream().mapToInt(Match::cost).min().orElseThrow();
        List<Match> best = matches.stream().filter(m -> m.cost() == bestCost).toList();
        if (best.size() == 1) return best.getFirst();
        List<Match> specific = best.stream().filter(a -> best.stream().allMatch(b -> a == b || moreSpecific(a, b))).toList();
        if (specific.size() == 1) return specific.getFirst();
        throw new IllegalArgumentException("Ambiguous Java overload; specify parameter type names");
    }

    private static boolean moreSpecific(Match a, Match b) {
        boolean strict = false;
        for (int i = 0; i < a.effectiveTypes().length; i++) {
            Class<?> left = boxed(a.effectiveTypes()[i]);
            Class<?> right = boxed(b.effectiveTypes()[i]);
            if (!right.isAssignableFrom(left)) return false;
            strict |= left != right;
        }
        if (!strict && a.executable() instanceof Method am && b.executable() instanceof Method bm) {
            return bm.getDeclaringClass().isAssignableFrom(am.getDeclaringClass())
                    && am.getDeclaringClass() != bm.getDeclaringClass();
        }
        return strict;
    }

    private static Match match(Executable executable, Object[] values, boolean expanded) {
        Class<?>[] types = executable.getParameterTypes();
        int fixed = expanded ? types.length - 1 : types.length;
        if (expanded ? values.length < fixed : values.length != fixed) return null;
        Object[] args = new Object[types.length];
        Class<?>[] effective = new Class<?>[values.length];
        int cost = expanded ? 1000 : 0;
        Object tail = expanded ? Array.newInstance(types[fixed].getComponentType(), values.length - fixed) : null;
        try {
            for (int i = 0; i < values.length; i++) {
                Class<?> target = expanded && i >= fixed ? types[fixed].getComponentType() : types[i];
                Conversion converted = convert(values[i], target);
                effective[i] = target;
                cost += converted.cost();
                if (expanded && i >= fixed) Array.set(tail, i - fixed, converted.value());
                else args[i] = converted.value();
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (expanded) args[fixed] = tail;
        return new Match(executable, args, cost, effective);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Conversion convert(Object value, Class<?> target) {
        Class<?> box = boxed(target);
        if (value == null) {
            if (target.isPrimitive()) throw new IllegalArgumentException("Null cannot convert to " + target.getTypeName());
            return new Conversion(null, 0);
        }
        if (box == value.getClass()) return new Conversion(value, target.isPrimitive() ? 1 : 0);
        if (box.isInstance(value)) return new Conversion(value, 10);
        if (target == Set.class && value instanceof Collection<?> coll && !(value instanceof Set<?>)) {
            return new Conversion(new LinkedHashSet<>(coll), 15);
        }
        if ((target == List.class || target == Collection.class || target == Iterable.class)
                && value.getClass().isArray()) {
            int length = Array.getLength(value);
            List<Object> list = new ArrayList<>(length);
            for (int i = 0; i < length; i++) {
                list.add(Array.get(value, i));
            }
            return new Conversion(list, 15);
        }
        if (target.isArray() && value instanceof Collection<?> coll) {
            Class<?> component = target.getComponentType();
            Object array = Array.newInstance(component, coll.size());
            int cost = 15;
            int i = 0;
            for (Object element : coll) {
                Conversion converted = convert(element, component);
                Array.set(array, i++, converted.value());
                cost += converted.cost();
            }
            return new Conversion(array, cost);
        }
        if (box == Character.class && value instanceof String s && s.length() == 1) {
            return new Conversion(s.charAt(0), 30);
        }
        if (target.isEnum() && value instanceof String s) {
            return new Conversion(Enum.valueOf((Class) target, s), 30);
        }
        if (box == Character.class && value instanceof Number number) {
            return new Conversion((char) integral(number, Character.MIN_VALUE, Character.MAX_VALUE), 25);
        }
        if (value instanceof Character character && Number.class.isAssignableFrom(box)) {
            Conversion converted = convert((int) character.charValue(), target);
            return new Conversion(converted.value(), converted.cost() + 2);
        }
        if (value instanceof Number number && Number.class.isAssignableFrom(box)) {
            int from = numericRank(value.getClass());
            int to = numericRank(box);
            if (from >= 0 && to >= 0) {
                Object converted;
                if (box == Byte.class) converted = (byte) integral(number, Byte.MIN_VALUE, Byte.MAX_VALUE);
                else if (box == Short.class) converted = (short) integral(number, Short.MIN_VALUE, Short.MAX_VALUE);
                else if (box == Integer.class) converted = (int) integral(number, Integer.MIN_VALUE, Integer.MAX_VALUE);
                else if (box == Long.class) converted = integral(number, Long.MIN_VALUE, Long.MAX_VALUE);
                else if (box == Float.class) converted = number.floatValue();
                else converted = number.doubleValue();
                return new Conversion(converted, to >= from ? 2 + to - from : 20 + from - to);
            }
        }
        throw new IllegalArgumentException("Cannot convert " + value.getClass().getTypeName() + " to " + target.getTypeName());
    }

    private static long integral(Number number, long minimum, long maximum) {
        try {
            BigDecimal decimal = number instanceof Float || number instanceof Double
                    ? new BigDecimal(number.doubleValue()) : new BigDecimal(number.toString());
            long value = decimal.longValueExact();
            if (value < minimum || value > maximum) throw new ArithmeticException("Out of range");
            return value;
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Cannot convert " + number + " to integral range " + minimum + ".." + maximum, e);
        }
    }

    private static int numericRank(Class<?> type) {
        if (type == Byte.class) return 0;
        if (type == Short.class) return 1;
        if (type == Integer.class) return 2;
        if (type == Long.class) return 3;
        if (type == Float.class) return 4;
        if (type == Double.class) return 5;
        return -1;
    }

    private static Class<?> boxed(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == char.class) return Character.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        return Void.class;
    }
}
