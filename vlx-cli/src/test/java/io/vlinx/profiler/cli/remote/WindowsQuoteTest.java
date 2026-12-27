package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies Windows argument quoting: strings quoted by {@link ProcessRunner#windowsQuote}
 * must round-trip identically when parsed back under {@code CommandLineToArgvW} rules.
 *
 * <p>The parser implements Microsoft's documented {@code CommandLineToArgvW} rules directly so
 * the test runs on any OS without spawning a Windows process.
 */
class WindowsQuoteTest {

    @Test
    void quotesSpacesBackslashesAndEmptyStringsRoundTripIntact() {
        List<String> arguments = List.of(
                "umask 077; tmp=$1; trap 'rm -f -- \"$tmp\"' EXIT; cat > \"$tmp\" && mv -f -- \"$tmp\" \"$2\"",
                "/tmp/vlx-e1-copy/binary space ' quote ; $ 0",
                "",
                "back\\slash\\",
                "trailing\\\"quote",
                "\\\\server\\share\\",
                "plain");
        StringBuilder line = new StringBuilder("kubectl.exe");
        for (String argument : arguments) {
            line.append(' ').append(ProcessRunner.windowsQuote(argument));
        }
        assertEquals(arguments, parse(line.toString()).subList(1, arguments.size() + 1));
    }

    /** Parses arguments after the program name using {@code CommandLineToArgvW} rules (2n backslashes before quote, 2n+1 backslashes before quote, literal otherwise). */
    private static List<String> parse(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean pending = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                int start = i;
                while (i < line.length() && line.charAt(i) == '\\') {
                    i++;
                }
                int count = i - start;
                if (i < line.length() && line.charAt(i) == '"') {
                    current.append("\\".repeat(count / 2));
                    if (count % 2 == 1) {
                        current.append('"');
                    } else {
                        inQuotes = !inQuotes;
                    }
                } else {
                    current.append("\\".repeat(count));
                    i--;
                }
                pending = true;
            } else if (c == '"') {
                inQuotes = !inQuotes;
                pending = true;
            } else if (c == ' ' && !inQuotes) {
                if (pending) {
                    out.add(current.toString());
                    current.setLength(0);
                    pending = false;
                }
            } else {
                current.append(c);
                pending = true;
            }
        }
        if (pending) {
            out.add(current.toString());
        }
        return out;
    }
}
