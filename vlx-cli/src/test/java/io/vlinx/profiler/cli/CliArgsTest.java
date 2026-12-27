package io.vlinx.profiler.cli;

import io.vlinx.profiler.protocol.VlxFormat;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for two silent CLI failure modes that neither throw nor exit with an error:
 * mistaking an option value for a positional filename, and omitting a snapshot section type
 * from {@code vlx info}.
 */
class CliArgsTest {

    @Test
    void optionValueIsNotTreatedAsPositionalArgument() {
        // In `vlx convert -o out.vlxsnap in.jfr`, `out.vlxsnap` does not start with `-`
        // but belongs to `-o`; misidentifying it would silently read the intended output path.
        String[] args = {"-o", "out.vlxsnap", "in.jfr"};
        assertEquals("in.jfr", VlxCli.positional(args, "-o"));
    }

    @Test
    void argumentAfterBooleanFlagRemainsPositional() {
        // `--list-dropped` takes no value, so the next token is the input file itself.
        String[] args = {"--list-dropped", "in.jfr"};
        assertEquals("in.jfr", VlxCli.positional(args, "-o", "--oop-size"));
    }

    @Test
    void leadingPositionalArgumentIsRecognized() {
        String[] args = {"in.jfr", "-o", "out.vlxsnap"};
        assertEquals("in.jfr", VlxCli.positional(args, "-o"));
    }

    @Test
    void returnsNullWhenNoPositionalArgumentPresent() {
        assertNull(VlxCli.positional(new String[]{"-o", "out.vlxsnap"}, "-o"));
        assertNull(VlxCli.positional(new String[0]));
    }

    @Test
    void trailingValueOptionWithoutArgumentDoesNotThrowOutOfBounds() {
        // A trailing option without its value must not throw ArrayIndexOutOfBoundsException here;
        // the command itself validates required option values.
        assertEquals("in.jfr", VlxCli.positional(new String[]{"in.jfr", "-o"}, "-o"));
        assertNull(VlxCli.positional(new String[]{"-o"}, "-o"));
    }

    @Test
    void everySectionTypeHasDisplayNameInInfoCommand() throws Exception {
        // Missing a section mapping silently hides that section in `vlx info`, making
        // "present but unrecognized" indistinguishable from "absent in snapshot".
        List<String> missing = new ArrayList<>();
        for (Field f : VlxFormat.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) || !f.getName().startsWith("SECTION_")
                    || f.getType() != int.class) {
                continue;
            }
            // META is the file header section displayed separately by `vlx info`.
            if ("SECTION_META".equals(f.getName()) || "SECTION_ENTRY_SIZE".equals(f.getName())) {
                continue;
            }
            int type = f.getInt(null);
            if (InfoCommand.sectionNameForTest(type) == null) {
                missing.add(f.getName() + " (" + type + ")");
            }
        }
        assertTrue(missing.isEmpty(),
                "Sections missing a display name in vlx info: " + missing);
    }

    @Test
    void sectionDisplayNamesAreUnique() throws Exception {
        // Duplicate labels would render two identical section rows in `vlx info`.
        List<String> names = new ArrayList<>();
        for (int type = 1; type <= VlxFormat.SECTION_TRACE_SPANS; type++) {
            String name = InfoCommand.sectionNameForTest(type);
            if (name != null) {
                assertTrue(!names.contains(name), "Duplicate section display name: " + name);
                names.add(name);
            }
        }
        assertNotNull(InfoCommand.sectionNameForTest(VlxFormat.SECTION_TRACE_SPANS));
    }
}
