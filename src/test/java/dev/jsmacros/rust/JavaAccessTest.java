// SPDX-License-Identifier: MIT
package dev.jsmacros.rust;

import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class JavaAccessTest {
    private final Fixture fixture = new Fixture();
    private final JavaAccess java = new JavaAccess(Map.of("Library", fixture));

    public enum Mode { FIRST, SECOND }

    public static class Fixture {
        public int count;
        public static String shared = "initial";

        public Fixture() {}
        public Fixture(int count) { this.count = count; }
        public String overload(int value) { return "int"; }
        public String overload(long value) { return "long"; }
        public String overload(String value) { return "string"; }
        public String nullable(String value) { return "string"; }
        public String nullable(Integer value) { return "integer"; }
        public String specific(Object value) { return "object"; }
        public String specific(CharSequence value) { return "sequence"; }
        public String join(String prefix, int... values) { return prefix + Arrays.toString(values); }
        public String mode(Mode value) { return value.name(); }
        public char character(char value) { return value; }
        public static long twice(long value) { return value * 2; }
        public void failure() throws IOException { throw new IOException("original cause"); }
        public void fatal() { throw new AssertionError("original error"); }
    }

    public static class GenericBase<T> {
        public T identity(T value) { return value; }
        public T value() { return null; }
    }

    public static class StringChild extends GenericBase<String> {
        @Override
        public String identity(String value) { return value; }
        @Override
        public String value() { return "child"; }
    }

    private String invoke(String name, String signature, String... args) throws Exception {
        String[] request = new String[args.length + 3];
        request[0] = java.encode(fixture);
        request[1] = name;
        request[2] = signature;
        System.arraycopy(args, 0, request, 3, args.length);
        return java.call("Java.call", request);
    }

    @Test
    void scalarsRoundTripWithoutEscaping() {
        for (Object value : new Object[]{null, true, false, 42, -3L, 1.5f, Double.NaN, "", "n\t\nhello"}) {
            assertEquals(value, java.decode(java.encode(value)));
        }
        assertEquals("i2", java.encode((short) 2));
        assertEquals("sX", java.encode('X'));
        assertEquals("n", java.encode(null));
    }

    @Test
    void exportsHaveIndependentExplicitLifetimes() throws Exception {
        String first = java.encode(fixture);
        String second = java.encode(fixture);
        assertNotEquals(first, second);
        assertSame(fixture, java.decode(first));
        assertEquals("n", java.call("Java.release", new String[]{first.substring(1)}));
        assertThrows(IllegalArgumentException.class, () -> java.decode(first));
        assertSame(fixture, java.decode(second));
        java.release(Long.parseLong(second.substring(1)));
        java.release(Long.parseLong(second.substring(1)));
        assertThrows(IllegalArgumentException.class, () -> java.decode(second));
    }

    @Test
    void handlesAreSafeAcrossConcurrentCallbacks() {
        var exports = ConcurrentHashMap.<String>newKeySet();
        IntStream.range(0, 1000).parallel().forEach(i -> {
            String handle = java.encode(fixture);
            assertTrue(exports.add(handle));
            assertSame(fixture, java.decode(handle));
            java.release(Long.parseLong(handle.substring(1)));
            assertThrows(IllegalArgumentException.class, () -> java.decode(handle));
        });
        assertEquals(1000, exports.size());
    }

    @Test
    void rootsIncludeLibrariesAndNullableContext() throws Exception {
        var roots = new LinkedHashMap<String, Object>();
        roots.put("Library", fixture);
        roots.put("event", fixture);
        roots.put("file", null);
        var access = new JavaAccess(roots);
        roots.clear();
        assertEquals("sLibrary\nevent\nfile", access.call("Java.roots", new String[]{}));
        assertSame(fixture, access.decode(access.call("Java.root", new String[]{"event"})));
        assertEquals("n", access.call("Java.root", new String[]{"file"}));
        assertThrows(IllegalArgumentException.class, () -> access.call("Java.root", new String[]{"missing"}));
    }

    @Test
    void resolvesOverloadsAndExplicitSignatures() throws Exception {
        assertEquals("sint", invoke("overload", "*", "i1"));
        assertEquals("slong", invoke("overload", "*", "j1"));
        assertEquals("sstring", invoke("overload", "*", "s1"));
        assertEquals("slong", invoke("overload", "long", "i1"));
        assertEquals("sint", invoke("overload", "int", "d1.0"));
        assertThrows(NoSuchMethodException.class, () -> invoke("overload", "int", "d1.5"));
        assertEquals("ssequence", invoke("specific", "*", "shello"));
        assertThrows(IllegalArgumentException.class, () -> invoke("nullable", "*", "n"));
        assertEquals("sstring", invoke("nullable", "java.lang.String", "n"));
        assertThrows(NoSuchMethodException.class, () -> invoke("overload", "boolean", "btrue"));
    }

    @Test
    void convertsEnumsCharactersAndVarargs() throws Exception {
        assertEquals("sSECOND", invoke("mode", "*", "sSECOND"));
        assertEquals("sX", invoke("character", "char", "sX"));
        assertEquals("sX", invoke("character", "char", "i88"));
        String characters = java.call("Java.array", new String[]{"char", "sX"});
        assertEquals("sX", java.call("Java.at", new String[]{characters, "0"}));
        assertEquals("sp[1, 2]", invoke("join", "*", "sp", "i1", "j2"));
        assertEquals("sp[]", invoke("join", "java.lang.String,int[]", "sp"));
        String array = java.call("Java.array", new String[]{"int", "i3", "i4"});
        assertEquals("sp[3, 4]", invoke("join", "*", "sp", array));
        assertThrows(NoSuchMethodException.class, () -> invoke("mode", "*", "sMISSING"));
    }

    @Test
    void createsObjectsAndAccessesFieldsAndStatics() throws Exception {
        String type = java.call("Java.class", new String[]{Fixture.class.getName()});
        assertSame(Fixture.class, java.decode(type));
        String object = java.call("Java.new", new String[]{type, "int", "i7"});
        assertEquals("i7", java.call("Java.get", new String[]{object, "count"}));
        assertEquals("n", java.call("Java.set", new String[]{object, "count", "j9"}));
        assertEquals("i9", java.call("Java.get", new String[]{object, "count"}));
        assertEquals("j6", java.call("Java.static", new String[]{type, "twice", "*", "i3"}));
        assertEquals("n", java.call("Java.setStatic", new String[]{type, "shared", "supdated"}));
        assertEquals("supdated", java.call("Java.getStatic", new String[]{type, "shared"}));
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.get", new String[]{object, "shared"}));
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.static", new String[]{object, "twice", "*", "i1"}));
        assertThrows(NoSuchFieldException.class, () -> java.call("Java.get", new String[]{object, "missing"}));
    }

    @Test
    void primitiveObjectAndNestedArraysRemainLive() throws Exception {
        String array = java.call("Java.array", new String[]{"int", "i1", "j2"});
        assertInstanceOf(int[].class, java.decode(array));
        assertEquals("i2", java.call("Java.length", new String[]{array}));
        assertEquals("i2", java.call("Java.at", new String[]{array, "1"}));
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.put", new String[]{array, "0", "d8.5"}));
        assertEquals("i1", java.call("Java.at", new String[]{array, "0"}));
        assertEquals("n", java.call("Java.put", new String[]{array, "0", "d8.0"}));
        assertEquals("i8", java.call("Java.at", new String[]{array, "0"}));
        String nested = java.call("Java.array", new String[]{"int[]", array});
        assertSame(java.decode(array), java.decode(java.call("Java.at", new String[]{nested, "0"})));
        String strings = java.call("Java.array", new String[]{"java.lang.String", "shello", "n"});
        assertEquals("n", java.call("Java.at", new String[]{strings, "1"}));
        assertThrows(IndexOutOfBoundsException.class, () -> java.call("Java.at", new String[]{array, "2"}));
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.array", new String[]{"int", "n"}));
    }

    @Test
    void dispatchesPublicInterfacesOnPrivateCollectionImplementations() throws Exception {
        String list = java.encode(List.of("a", "b"));
        assertEquals("i2", java.call("Java.call", new String[]{list, "size", ""}));
        assertEquals("sb", java.call("Java.call", new String[]{list, "get", "int", "i1"}));
        String wrapped = java.encode(Collections.unmodifiableList(new ArrayList<>(List.of("x"))));
        assertEquals("sx", java.call("Java.call", new String[]{wrapped, "get", "*", "i0"}));
        String map = java.encode(Map.of("key", "value"));
        assertEquals("svalue", java.call("Java.call", new String[]{map, "get", "java.lang.Object", "skey"}));
        String callback = java.encode((Runnable) () -> fixture.count++);
        assertEquals("n", java.call("Java.call", new String[]{callback, "run", ""}));
        assertEquals(1, fixture.count);
    }

    @Test
    void keepsPublicBridgeRoutesWithoutDuplicatingOverloads() throws Exception {
        String comparator = java.encode(String.CASE_INSENSITIVE_ORDER);
        assertEquals("i0", java.call("Java.call", new String[]{comparator, "compare", "*", "sA", "sa"}));
        assertEquals("i0", java.call("Java.call", new String[]{comparator, "compare", "java.lang.Object,java.lang.Object", "sA", "sa"}));
        StringBuilder builder = new StringBuilder("abc");
        String handle = java.encode(builder);
        assertEquals("i" + builder.capacity(), java.call("Java.call", new String[]{handle, "capacity", "*"}));
        assertEquals("n", java.call("Java.call", new String[]{handle, "setLength", "int", "i1"}));
        assertEquals("a", builder.toString());
        assertSame(builder, java.decode(java.call("Java.call", new String[]{handle, "append", "*", "sb"})));
        assertEquals("ab", builder.toString());
        String child = java.encode(new StringChild());
        assertEquals("schild", java.call("Java.call", new String[]{child, "value", "*"}));
        assertEquals("sx", java.call("Java.call", new String[]{child, "identity", "*", "sx"}));
        assertEquals("sx", java.call("Java.call", new String[]{child, "identity", "java.lang.Object", "sx"}));
    }

    @Test
    void integralConversionsRejectFractionsNonFiniteValuesAndOverflow() throws Exception {
        for (String type : List.of("byte", "short", "int", "long", "char")) {
            for (String value : List.of("d1.5", "f1.5", "dNaN", "fNaN", "dInfinity", "d-Infinity", "d1e100")) {
                assertThrows(IllegalArgumentException.class,
                        () -> java.call("Java.array", new String[]{type, value}), type + ": " + value);
            }
        }
        for (String[] invalid : new String[][]{
                {"byte", "i128"}, {"byte", "i-129"}, {"short", "i32768"}, {"short", "i-32769"},
                {"int", "j2147483648"}, {"int", "j-2147483649"}, {"int", "d2147483647.5"},
                {"long", "d0x1.0p63"}, {"long", "d-0x1.0000000000001p63"},
                {"char", "i-1"}, {"char", "i65536"}, {"char", "j4294967384"}}) {
            assertThrows(IllegalArgumentException.class, () -> java.call("Java.array", invalid), Arrays.toString(invalid));
        }
        for (String[] valid : new String[][]{
                {"byte", "i-128"}, {"byte", "i127"}, {"short", "i-32768"}, {"short", "i32767"},
                {"int", "j-2147483648"}, {"int", "j2147483647"},
                {"long", "d-0x1.0p63"}, {"long", "d0x1.fffffffffffffp62"},
                {"char", "i0"}, {"char", "i65535"}}) {
            assertEquals(1, Array.getLength(java.decode(java.call("Java.array", valid))));
        }
        assertThrows(NoSuchMethodException.class, () -> invoke("character", "char", "i65536"));
        assertThrows(NoSuchMethodException.class, () -> invoke("overload", "int", "j2147483648"));
        assertThrows(NoSuchMethodException.class, () -> invoke("join", "*", "sp", "d1.5"));
        String receiver = java.encode(fixture);
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.set", new String[]{receiver, "count", "d1.5"}));
        assertEquals(0, fixture.count);
        String type = java.encode(Fixture.class);
        assertThrows(NoSuchMethodException.class, () -> java.call("Java.new", new String[]{type, "int", "d1.5"}));
    }

    @Test
    void propagatesOriginalCausesAndRejectsInvalidRequests() {
        assertEquals("original cause", assertThrows(IOException.class, () -> invoke("failure", "")).getMessage());
        assertEquals("original error", assertThrows(AssertionError.class, () -> invoke("fatal", "")).getMessage());
        for (String invalid : new String[]{"", "null", "b1", "iabc", "h999999", "xhello"}) {
            assertThrows(IllegalArgumentException.class, () -> java.decode(invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.call", new String[]{}));
        assertThrows(IllegalArgumentException.class, () -> java.call("Java.unknown", new String[]{}));
        assertThrows(ClassNotFoundException.class, () -> java.call("Java.class", new String[]{"missing.Type"}));
        assertThrows(NoSuchMethodException.class, () -> invoke("overload", "int", "n"));
    }

    public static class CollectionReceiver {
        public String joinArray(String[] items) {
            return String.join(",", items);
        }

        public String joinSet(java.util.Set<String> items) {
            var sorted = new ArrayList<>(items);
            Collections.sort(sorted);
            return String.join(",", sorted);
        }
    }

    @Test
    void supportsBulkListsMapsBytesIndexingInstanceofAndCollectionConversion() throws Exception {
        var receiver = new CollectionReceiver();
        var access = new JavaAccess(Map.of("Receiver", receiver));

        String list = access.call("Java.list", new String[]{"sa", "sb"});
        assertEquals("btrue", access.call("Java.instanceof", new String[]{list, List.class.getName()}));
        assertEquals("bfalse", access.call("Java.instanceof", new String[]{list, Map.class.getName()}));
        assertEquals("bfalse", access.call("Java.instanceof", new String[]{"n", List.class.getName()}));
        assertThrows(ClassNotFoundException.class,
                () -> access.call("Java.instanceof", new String[]{list, "missing.Type"}));

        assertEquals("sb", access.call("Java.index", new String[]{list, "i1"}));
        assertEquals("n", access.call("Java.setIndex", new String[]{list, "i1", "sc"}));
        String encodedList = access.call("Java.toList", new String[]{list});
        assertEquals("s" + hex("a") + "\n" + hex("c"), encodedList);

        String set = access.call("Java.setOf", new String[]{"sx", "sy", "sx"});
        assertEquals("s" + hex("x") + "\n" + hex("y"), access.call("Java.toList", new String[]{set}));

        String stream = access.encode(List.of("u", "v").stream());
        assertEquals("s" + hex("u") + "\n" + hex("v"), access.call("Java.toList", new String[]{stream}));
        assertEquals("s" + hex("a") + "\n" + hex("b"),
                access.call("Java.toList", new String[]{access.encode(List.of("a", "b").iterator())}));

        String map = access.call("Java.map", new String[]{"sk1", "i10", "sk2", "i20"});
        assertEquals("i10", access.call("Java.index", new String[]{map, "sk1"}));
        assertEquals("n", access.call("Java.setIndex", new String[]{map, "sk2", "i25"}));
        assertEquals("s" + hex("k1") + "\t" + hexInt(10) + "\n" + hex("k2") + "\t" + hexInt(25),
                access.call("Java.toMap", new String[]{map}));
        assertThrows(IllegalArgumentException.class, () -> access.call("Java.map", new String[]{"sk1"}));

        String bytes = access.call("Java.bytes", new String[]{"00ff2a"});
        assertArrayEquals(new byte[]{0, (byte) 0xff, 42}, (byte[]) access.decode(bytes));
        assertEquals("s00ff2a", access.call("Java.toBytes", new String[]{bytes}));
        String emptyBytes = access.call("Java.bytes", new String[]{""});
        assertEquals("s", access.call("Java.toBytes", new String[]{emptyBytes}));
        assertEquals("n", access.call("Java.toBytes", new String[]{"n"}));

        String intArray = access.call("Java.array", new String[]{"int", "i4", "i5"});
        assertEquals("i5", access.call("Java.index", new String[]{intArray, "i1"}));
        assertEquals("n", access.call("Java.setIndex", new String[]{intArray, "i1", "i9"}));
        assertEquals("s" + hexInt(4) + "\n" + hexInt(9), access.call("Java.toList", new String[]{intArray}));

        String recv = access.encode(receiver);
        assertEquals("sa,c", access.call("Java.call",
                new String[]{recv, "joinArray", "java.lang.String[]", list}));
        assertEquals("sa,c", access.call("Java.call",
                new String[]{recv, "joinSet", "java.util.Set", list}));
    }

    private static String hex(String value) {
        return HexFormat.of().formatHex(("s" + value).getBytes(StandardCharsets.UTF_8));
    }

    private static String hexInt(int value) {
        return HexFormat.of().formatHex(("i" + value).getBytes(StandardCharsets.UTF_8));
    }
}
