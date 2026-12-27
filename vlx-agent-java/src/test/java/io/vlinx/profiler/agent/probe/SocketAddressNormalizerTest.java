package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link SocketAddressNormalizer}: numbered host suffixes collapse into {@code {}} while
 * ports are always preserved so distinct services on the same host are never merged.
 */
class SocketAddressNormalizerTest {

    private static String normalize(String address) {
        char[] out = new char[SocketAddressNormalizer.MAX_LENGTH];
        int len = SocketAddressNormalizer.normalize(address, out);
        return new String(out, 0, len);
    }

    @Test
    void hostNumberSuffixesCollapsedWhilePreservingPort() {
        assertEquals("db-{}.internal:5432", normalize("db-01.internal:5432"));
        assertEquals("db-{}.internal:5432", normalize("db-17.internal:5432"));
    }

    @Test
    void differentPortsOnSameHostRemainSeparate() {
        assertEquals("cache.internal:6379", normalize("cache.internal:6379"));
        assertEquals("cache.internal:5432", normalize("cache.internal:5432"));
    }

    @Test
    void digitsInsideDomainSuffixArePreserved() {
        // Region numbers such as us-west-2 vs. us-east-1 must remain distinct
        assertEquals("s3.us-west-2.amazonaws.com:443",
                normalize("s3.us-west-2.amazonaws.com:443"));
    }

    @Test
    void ipLiteralsArePreservedVerbatim() {
        assertEquals("10.0.3.24:5432", normalize("10.0.3.24:5432"));
        assertEquals("127.0.0.1:18781", normalize("127.0.0.1:18781"));
    }

    @Test
    void singleDigitSuffixInProductNameIsNotTreatedAsHostNumber() {
        // Requires >= 2 digits preceded by >= 2 characters so product names like s3 stay intact
        assertEquals("s3.amazonaws.com:443", normalize("s3.amazonaws.com:443"));
        assertEquals("web1:8080", normalize("web1:8080"));
    }

    @Test
    void unqualifiedHostnamesWithNumberSuffixAreNormalized() {
        assertEquals("worker{}:9000", normalize("worker07:9000"));
    }

    @Test
    void plainHostnamesWithoutDigitsAreUnchanged() {
        assertEquals("localhost:8080", normalize("localhost:8080"));
    }

    @Test
    void longHostnamesNeverTruncatePort() {
        StringBuilder host = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            host.append("averylongsegment.");
        }
        String result = normalize(host + "host-01.example.com:5432");
        org.junit.jupiter.api.Assertions.assertTrue(result.endsWith(":5432"),
                "Port must not be truncated: " + result);
        org.junit.jupiter.api.Assertions.assertTrue(
                result.length() <= SocketAddressNormalizer.MAX_LENGTH);
    }

    @Test
    void addressesWithoutPortAreNormalized() {
        assertEquals("db-{}.internal", normalize("db-01.internal"));
    }

    @Test
    void bufferBoundaryInsidePlaceholderLeavesNoStaleCharacters() {
        // When only 1 character remains before the port reservation and "{}" needs 2 chars,
        // the returned length must reflect only actually written characters so reused thread-local
        // buffer contents never leak through.
        for (int size = 3; size <= 26; size++) {
            char[] out = new char[size];
            java.util.Arrays.fill(out, '~');
            int len = SocketAddressNormalizer.normalize("db-01.internal:5432", out);
            for (int i = 0; i < len; i++) {
                org.junit.jupiter.api.Assertions.assertNotEquals('~', out[i],
                        "Unwritten stale char at index " + i + " counted in length for buffer size " + size);
            }
        }
    }

    @Test
    void nullAndEmptyInputsHandledSafely() {
        assertEquals(0, SocketAddressNormalizer.normalize(null, new char[16]));
        assertEquals("", normalize(""));
    }
}
