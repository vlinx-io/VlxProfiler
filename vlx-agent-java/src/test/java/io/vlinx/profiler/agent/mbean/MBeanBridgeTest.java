package io.vlinx.profiler.agent.mbean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link MBeanBridge} against the platform {@code MBeanServer} of the test JVM,
 * plus pure conversion, formatting, and JSON escaping checks.
 */
class MBeanBridgeTest {

    @AfterEach
    void reset() {
        MBeanBridge.setReadOnly(false);
        MBeanBridge.clearSubscriptions();
    }

    // ---------------- Platform MBeanServer Queries ----------------

    @Test
    void listsPlatformMBeansInCurrentJvm() {
        String reply = MBeanBridge.handle("{\"op\":\"list\"}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("java.lang:type=Memory"), reply);
        assertTrue(reply.contains("java.lang:type=Threading"), reply);
    }

    @Test
    void readsMBeanAttributesValuesAndOperationsInline() {
        String reply = MBeanBridge.handle("{\"op\":\"info\",\"name\":\"java.lang:type=Memory\"}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("HeapMemoryUsage"), reply);
        assertTrue(reply.contains("\"value\""), reply);
        assertTrue(reply.contains("\"name\":\"gc\""), reply);
        assertTrue(reply.contains("\"callable\":true"), reply);
    }

    @Test
    void readsSingleAttribute() {
        String reply = MBeanBridge.handle(
                "{\"op\":\"read\",\"name\":\"java.lang:type=Runtime\",\"attr\":\"Name\"}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("\"attr\":\"Name\""), reply);
    }

    @Test
    void nonexistentMBeanReturnsStructuredErrorWithoutThrowing() {
        String reply = MBeanBridge.handle("{\"op\":\"info\",\"name\":\"nosuch:type=thing\"}");
        assertTrue(reply.contains("\"ok\":false"), reply);
        assertTrue(reply.contains("error"), reply);
    }

    @Test
    void unknownOrMissingOperationReturnsError() {
        assertTrue(MBeanBridge.handle("{\"op\":\"nonsense\"}").contains("Unknown operation"));
        assertTrue(MBeanBridge.handle("{}").contains("Missing 'op' field"));
    }

    // ---------------- Read-Only Mode ----------------

    @Test
    void readOnlyModeRejectsWriteAndInvokeAndExplainsOption() {
        MBeanBridge.setReadOnly(true);
        assertTrue(MBeanBridge.isReadOnly());

        String write = MBeanBridge.handle("{\"op\":\"write\",\"name\":\"java.lang:type=Memory\","
                + "\"attr\":\"Verbose\",\"value\":\"true\"}");
        assertTrue(write.contains("\"ok\":false"), write);
        assertTrue(write.contains("mbeanreadonly=true"),
                "Error message should explain which attach option enabled read-only mode: " + write);

        String invoke = MBeanBridge.handle(
                "{\"op\":\"invoke\",\"name\":\"java.lang:type=Memory\",\"op2\":\"gc\"}");
        assertTrue(invoke.contains("\"ok\":false"), invoke);
        assertTrue(invoke.contains("mbeanreadonly=true"), invoke);

        // Read queries remain unaffected in read-only mode.
        assertTrue(MBeanBridge.handle("{\"op\":\"list\"}").contains("\"ok\":true"));
    }

    @Test
    void reportsReadOnlyFlagInResponses() {
        assertTrue(MBeanBridge.handle("{\"op\":\"list\"}").contains("\"readOnly\":false"));
        MBeanBridge.setReadOnly(true);
        assertTrue(MBeanBridge.handle("{\"op\":\"list\"}").contains("\"readOnly\":true"));
    }

    // ---------------- Value Conversion ----------------

    @Test
    void convertsStringInputsToDeclaredScalarTypes() {
        assertEquals(42, MBeanBridge.convert("42", "int"));
        assertEquals(42L, MBeanBridge.convert("42", "long"));
        assertEquals(4.5d, MBeanBridge.convert("4.5", "double"));
        assertEquals(Boolean.TRUE, MBeanBridge.convert("true", "boolean"));
        assertEquals(Boolean.FALSE, MBeanBridge.convert("FALSE", "java.lang.Boolean"));
        assertEquals("keep as is", MBeanBridge.convert("keep as is", "java.lang.String"));
    }

    @Test
    void rejectsInvalidOrUnsupportedTypeConversionsExplicitly() {
        // Boolean conversion must reject arbitrary text rather than silently coercing via Boolean.valueOf.
        IllegalArgumentException bool = assertThrows(IllegalArgumentException.class,
                () -> MBeanBridge.convert("maybe", "boolean"));
        assertTrue(bool.getMessage().contains("'true' or 'false'"), bool.getMessage());

        IllegalArgumentException complex = assertThrows(IllegalArgumentException.class,
                () -> MBeanBridge.convert("{}", "javax.management.openmbean.CompositeData"));
        assertTrue(complex.getMessage().contains("cannot convert"), complex.getMessage());
        assertTrue(complex.getMessage().contains("CompositeData"), complex.getMessage());

        assertThrows(NumberFormatException.class, () -> MBeanBridge.convert("not a number", "int"));
    }

    // ---------------- Value Formatting ----------------

    @Test
    void formatsCommonValueTypesAsReadableStrings() {
        assertEquals("null", MBeanBridge.stringify(null));
        assertEquals("42", MBeanBridge.stringify(42));
        assertEquals("[1, 2, 3]", MBeanBridge.stringify(new int[]{1, 2, 3}));
        assertEquals("[a, b]", MBeanBridge.stringify(List.of("a", "b")));

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("x", 1);
        map.put("y", 2);
        assertEquals("{x=1, y=2}", MBeanBridge.stringify(map));
    }

    @Test
    void truncatesOversizedValuesWithExplicitTruncationNotice() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 10_000; i++) {
            huge.append('x');
        }
        String text = MBeanBridge.stringify(huge.toString());
        assertTrue(text.length() < 10_000);
        assertTrue(text.contains("more chars"),
                "Truncated values must explicitly indicate how many characters were omitted");
    }

    @Test
    void summarizesLongCollectionsWithTotalItemCount() {
        List<Integer> many = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            many.add(i);
        }
        assertTrue(MBeanBridge.stringify(many).contains("500 items total"));
    }

    // ---------------- JSON Escaping ----------------

    @Test
    void escapesQuotesNewlinesTabsAndBackslashesInJsonStrings() {
        String text = new Json().beginObject()
                .field("v", "has \"quotes\" and \n newline \t plus \\ backslash")
                .endObject().toString();
        assertTrue(text.contains("\\\""), text);
        assertTrue(text.contains("\\n"), text);
        assertTrue(text.contains("\\t"), text);
        assertTrue(text.contains("\\\\"), text);
        assertFalse(text.contains("\n"), "Raw newline must never appear inside a JSON string");
    }

    @Test
    void escapesControlCharactersAsUnicodeSequences() {
        String control = String.valueOf((char) 1);
        String text = new Json().beginObject().field("v", "a" + control + "b")
                .endObject().toString();
        assertTrue(text.contains("\\u0001"), text);
    }

    // ---------------- Parameterized Operations ----------------

    @Test
    void selectsOverloadByParameterConvertibilityNotArityAlone() {
        // java.lang:type=Threading exposes both getThreadCpuTime(long) and getThreadCpuTime(long[]),
        // both taking 1 parameter. Selection must match the convertible scalar overload.
        String reply = MBeanBridge.handle("{\"op\":\"invoke\","
                + "\"name\":\"java.lang:type=Threading\","
                + "\"op2\":\"getThreadCpuTime\",\"args\":[\"1\"]}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("\"result\""), reply);
    }

    @Test
    void reportsAvailableOverloadCountWhenArityDoesNotMatch() {
        String reply = MBeanBridge.handle("{\"op\":\"invoke\","
                + "\"name\":\"java.lang:type=Threading\","
                + "\"op2\":\"getThreadCpuTime\",\"args\":[\"1\",\"2\",\"3\"]}");
        assertTrue(reply.contains("\"ok\":false"), reply);
        assertTrue(reply.contains("overload"), reply);
    }

    @Test
    void reportsFailingArgumentIndexWhenParameterConversionFails() {
        String reply = MBeanBridge.handle("{\"op\":\"invoke\","
                + "\"name\":\"java.lang:type=Threading\","
                + "\"op2\":\"getThreadCpuTime\",\"args\":[\"notanumber\"]}");
        assertTrue(reply.contains("\"ok\":false"), reply);
        assertTrue(reply.contains("Argument 1"), reply);
    }

    @Test
    void marksOnlySimpleParameterOperationsAsCallable() {
        String reply = MBeanBridge.handle(
                "{\"op\":\"info\",\"name\":\"java.lang:type=Threading\"}");
        // Both callable:true (e.g. getThreadCpuTime(long)) and callable:false (e.g. long[]) must appear.
        assertTrue(reply.contains("\"callable\":true"), reply);
        assertTrue(reply.contains("\"callable\":false"), reply);
    }

    @Test
    void extractsStringArgumentArraysFromRequests() {
        assertEquals(List.of("a", "b"),
                MBeanBridge.fieldArray("{\"args\":[\"a\",\"b\"]}", "args"));
        assertEquals(List.of(), MBeanBridge.fieldArray("{\"args\":[]}", "args"));
        assertEquals(List.of(), MBeanBridge.fieldArray("{}", "args"));
        assertEquals(List.of("say \"hi\""),
                MBeanBridge.fieldArray("{\"args\":[\"say \\\"hi\\\"\"]}", "args"));
    }

    // ---------------- Notifications ----------------

    @Test
    void subscribesIdempotentlyToNotificationEmitterMBean() {
        String reply = MBeanBridge.handle("{\"op\":\"subscribe\","
                + "\"name\":\"JMImplementation:type=MBeanServerDelegate\"}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("\"already\":false"), reply);

        // Duplicate subscription must succeed without registering a second listener.
        String again = MBeanBridge.handle("{\"op\":\"subscribe\","
                + "\"name\":\"JMImplementation:type=MBeanServerDelegate\"}");
        assertTrue(again.contains("\"already\":true"), again);
    }

    @Test
    void rejectsSubscriptionOnNonEmitterMBean() {
        String reply = MBeanBridge.handle(
                "{\"op\":\"subscribe\",\"name\":\"java.lang:type=Runtime\"}");
        assertTrue(reply.contains("\"ok\":false"), reply);
        assertTrue(reply.contains("does not support notifications"),
                "Expected clear error when MBean does not emit notifications: " + reply);
    }

    @Test
    void unsubscribingUnsubscribedMBeanSucceedsCleanly() {
        String reply = MBeanBridge.handle(
                "{\"op\":\"unsubscribe\",\"name\":\"java.lang:type=Memory\"}");
        assertTrue(reply.contains("\"ok\":true"), reply);
        assertTrue(reply.contains("\"wasSubscribed\":false"), reply);
    }

    @Test
    void drainingNotificationsClearsBuffer() {
        String first = MBeanBridge.handle("{\"op\":\"notifications\"}");
        assertTrue(first.contains("\"ok\":true"), first);
        assertTrue(first.contains("\"dropped\""), first);
        assertTrue(first.contains("\"subscribed\""), first);

        String second = MBeanBridge.handle("{\"op\":\"notifications\"}");
        assertTrue(second.contains("\"count\":0"),
                "Drained notifications must not be returned twice: " + second);
    }

    // ---------------- Request Field Parsing ----------------

    @Test
    void extractsNamedFieldsFromRequestJson() {
        String request = "{\"op\":\"read\",\"name\":\"java.lang:type=Memory\",\"attr\":\"Verbose\"}";
        assertEquals("read", MBeanBridge.field(request, "op"));
        assertEquals("java.lang:type=Memory", MBeanBridge.field(request, "name"));
        assertEquals("Verbose", MBeanBridge.field(request, "attr"));
        assertNull(MBeanBridge.field(request, "nosuchkey"));
        assertNull(MBeanBridge.field(null, "op"));
    }

    @Test
    void preservesCommasEqualsAndSpacesInsideObjectNames() {
        String request = "{\"name\":\"java.lang:name=G1 Eden Space,type=MemoryPool\"}";
        assertEquals("java.lang:name=G1 Eden Space,type=MemoryPool",
                MBeanBridge.field(request, "name"));
    }

    @Test
    void jsonStringsDecodeAllStandardEscapes() {
        String value = "quote\" slash\\ newline\n return\r tab\t back\b form\f \u63a7\u5236" + (char) 1;
        String request = new Json().beginObject().field("name", value).endObject().toString();
        assertEquals(value, MBeanBridge.field(request, "name"));
        assertEquals("/\u4e2d\u6587", MBeanBridge.field("{\"name\":\"\\/\\u4e2d\\u6587\"}", "name"));
    }

    @Test
    void malformedStringValuesAreRejectedWithoutReadingAnotherField() {
        for (String value : List.of("\\q", "\\u123", "\\uZZZZ", "line\nraw")) {
            assertNull(MBeanBridge.field("{\"name\":\"" + value + "\"}", "name"));
        }
        assertNull(MBeanBridge.field("{\"name\":null,\"attr\":\"other\"}", "name"));
        assertNull(MBeanBridge.field("{\"name\":\"unterminated", "name"));
    }

    public interface QuotedBeanMBean { String getValue(); }
    public static final class QuotedBean implements QuotedBeanMBean {
        public String getValue() { return "quoted-object-name"; }
    }

    @Test
    void quotedObjectNameResolvesInTheRealPlatformMBeanServer() throws Exception {
        var server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
        var name = new javax.management.ObjectName("io.vlinx.profiler.test:type=PodTarget,name=\"app\"");
        server.registerMBean(new javax.management.StandardMBean(new QuotedBean(), QuotedBeanMBean.class), name);
        try {
            String request = new Json().beginObject().field("op", "info")
                    .field("name", name.toString()).endObject().toString();
            String reply = MBeanBridge.handle(request);
            assertTrue(reply.contains("\"ok\":true"), reply);
            assertTrue(reply.contains("quoted-object-name"), reply);
        } finally {
            server.unregisterMBean(name);
        }
    }
}
