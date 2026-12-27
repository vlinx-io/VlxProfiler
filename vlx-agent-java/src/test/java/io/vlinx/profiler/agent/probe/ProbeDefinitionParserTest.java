package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests both custom probe definition syntaxes (YAML file and inline CLI option).
 *
 * <p>Verifies two invariants: both forms parse into identical {@link ProbeDefinition} structures,
 * and syntax or validation errors report the exact offending line number.
 */
class ProbeDefinitionParserTest {

    private static final String SAMPLE =
            "probes:\n"
            + "  - name: dubbo\n"
            + "    displayName: Dubbo\n"
            + "    classes: \"org.apache.dubbo.rpc.filter.**\"\n"
            + "    methods:\n"
            + "      - method: invoke\n"
            + "        payload: arg1.getMethodName()\n"
            + "  - name: batchjob\n"
            + "    displayName: Batch Job\n"
            + "    classes: com.example.job.*Job\n"
            + "    methods:\n"
            + "      - method: run\n"
            + "        kind: split\n"
            + "        payload: this.getJobName()\n";

    @Test
    void parsesBothProbesFromYaml() {
        List<ProbeDefinition> defs = ProbeDefinitionParser.parseYaml(SAMPLE, "probes.yaml");
        assertEquals(2, defs.size());

        ProbeDefinition dubbo = defs.get(0);
        assertEquals("dubbo", dubbo.name());
        assertEquals("Dubbo", dubbo.displayName());
        assertTrue(dubbo.classes().matches("org/apache/dubbo/rpc/filter/AccessLogFilter"));
        assertEquals(1, dubbo.methods().size());
        assertEquals("invoke", dubbo.methods().get(0).method);
        assertEquals("getMethodName", dubbo.methods().get(0).payload.methodAt(0));
        assertEquals(ProbeDefinition.KIND_PAYLOAD, dubbo.methods().get(0).kind);
        assertTrue(!dubbo.isSplit());

        ProbeDefinition job = defs.get(1);
        assertEquals("Batch Job", job.displayName());
        assertEquals(ProbeDefinition.KIND_SPLIT, job.methods().get(0).kind);
        assertTrue(job.isSplit());
        assertEquals(PayloadChain.ROOT_THIS, job.methods().get(0).payload.rootKind());
    }

    @Test
    void inlineSyntaxProducesSameStructureAsYaml() {
        ProbeDefinition fromFile = ProbeDefinitionParser.parseYaml(SAMPLE, "probes.yaml").get(0);
        ProbeDefinition fromCli = ProbeDefinitionParser.parseInline(
                "dubbo:org.apache.dubbo.rpc.filter.**:invoke:arg1.getMethodName()").get(0);

        assertEquals(fromFile.name(), fromCli.name());
        assertEquals(fromFile.classes().pattern(), fromCli.classes().pattern());
        assertEquals(fromFile.methods().get(0).method, fromCli.methods().get(0).method);
        assertEquals(fromFile.methods().get(0).payload.source(),
                fromCli.methods().get(0).payload.source());
        assertEquals(fromFile.methods().get(0).kind, fromCli.methods().get(0).kind);
    }

    @Test
    void inlineSyntaxSupportsSplitAndBareRules() {
        ProbeDefinition split = ProbeDefinitionParser.parseInline(
                "job:com.example.job.*Job:run:this.getJobName():split").get(0);
        assertTrue(split.isSplit());

        ProbeDefinition bare = ProbeDefinitionParser.parseInline(
                "job:com.example.job.*Job:run").get(0);
        assertNull(bare.methods().get(0).payload);
    }

    @Test
    void semicolonSeparatesMultipleInlineDefinitions() {
        List<ProbeDefinition> defs = ProbeDefinitionParser.parseInline(
                "a:com.a.**:run;b:com.b.**:call:arg0");
        assertEquals(2, defs.size());
        assertEquals("b", defs.get(1).name());
    }

    @Test
    void reportsExactLineForInvalidClassPattern() {
        String text = "probes:\n"
                + "  - name: bad\n"
                + "    classes: com.*.job.*Job\n"
                + "    methods:\n"
                + "      - method: run\n";
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(text, "probes.yaml"));
        assertEquals("probes.yaml line 3", e.where());
    }

    @Test
    void reportsExactLineForInvalidPayloadChain() {
        String text = "probes:\n"
                + "  - name: bad\n"
                + "    classes: com.example.**\n"
                + "    methods:\n"
                + "      - method: run\n"
                + "        payload: arg0.a().b().c().d()\n";
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(text, "probes.yaml"));
        assertEquals("probes.yaml line 6", e.where());
        assertTrue(e.getMessage().contains("at most 3"), e.getMessage());
    }

    @Test
    void reportsUnknownKeyAndLineNumber() {
        String text = "probes:\n"
                + "  - name: bad\n"
                + "    clases: com.example.**\n"
                + "    methods:\n"
                + "      - method: run\n";
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(text, "probes.yaml"));
        assertTrue(e.getMessage().contains("clases"), e.getMessage());
        assertEquals("probes.yaml line 3", e.where());
    }

    @Test
    void reportsMissingRequiredFields() {
        String noMethods = "probes:\n"
                + "  - name: bad\n"
                + "    classes: com.example.**\n";
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(noMethods, "probes.yaml"));
        assertTrue(e.getMessage().contains("methods"), e.getMessage());

        String noClasses = "probes:\n"
                + "  - name: bad\n"
                + "    methods:\n"
                + "      - method: run\n";
        ProbeDefinitionException e2 = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(noClasses, "probes.yaml"));
        assertTrue(e2.getMessage().contains("classes"), e2.getMessage());
    }

    @Test
    void rejectsTabIndentationWithClearMessage() {
        String text = "probes:\n\t- name: bad\n";
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(text, "probes.yaml"));
        assertTrue(e.getMessage().contains("tab"), e.getMessage());
    }

    @Test
    void ignoresCommentsAndBlankLines() {
        String text = "# Top-level comment\n"
                + "probes:\n"
                + "\n"
                + "  - name: dubbo   # Trailing comment\n"
                + "    classes: com.example.**\n"
                + "    methods:\n"
                + "      - method: run\n";
        List<ProbeDefinition> defs = ProbeDefinitionParser.parseYaml(text, "probes.yaml");
        assertEquals(1, defs.size());
        assertEquals("dubbo", defs.get(0).name());
        assertNotNull(defs.get(0).classes());
    }

    @Test
    void parsesValidNormalizeModeAndRejectsInvalidModeAtLine() {
        String sql = "probes:\n"
                + "  - name: mydb\n"
                + "    classes: com.example.**\n"
                + "    normalize: sql\n"
                + "    methods:\n"
                + "      - method: run\n"
                + "        payload: arg0\n";
        assertEquals(ProbePayloadCache.KIND_SQL,
                ProbeDefinitionParser.parseYaml(sql, "probes.yaml").get(0).payloadKind());

        String wrong = sql.replace("normalize: sql", "normalize: sqll");
        ProbeDefinitionException e = assertThrows(ProbeDefinitionException.class,
                () -> ProbeDefinitionParser.parseYaml(wrong, "probes.yaml"));
        assertEquals("probes.yaml line 4", e.where());
    }
}
