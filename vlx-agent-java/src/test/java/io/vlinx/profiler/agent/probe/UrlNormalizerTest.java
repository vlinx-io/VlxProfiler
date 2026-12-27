package io.vlinx.profiler.agent.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Tests for {@link UrlNormalizer}.
 *
 * <p>URL parameter detection must err on the side of preserving static segments rather than
 * over-replacing: falsely replacing a route segment merges two distinct endpoints into one
 * latency bucket, whereas leaving an unrecognized parameter merely produces extra templates.
 */
class UrlNormalizerTest {

    private static String norm(String url) {
        char[] buf = new char[UrlNormalizer.MAX_LENGTH];
        int len = UrlNormalizer.normalize(url, buf);
        return new String(buf, 0, len);
    }

    @Test
    void replacesNumericPathSegmentsWithPlaceholder() {
        assertEquals("GET /user/{}/order/{}", norm("GET /user/123/order/456"));
        assertEquals(norm("GET /user/123"), norm("GET /user/999999"));
        assertEquals("GET /orders/{}", norm("GET /orders/1"));
    }

    @Test
    void replacesUuidsAndLongHexSegmentsWithPlaceholder() {
        assertEquals("GET /session/{}",
                norm("GET /session/3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
        assertEquals("GET /blob/{}", norm("GET /blob/a3f5c9d2e8b14760aa93"));
    }

    @Test
    void stripsQueryString() {
        assertEquals("GET /orders", norm("GET /orders?page=2&size=20"));
        assertEquals(norm("GET /orders?page=2"), norm("GET /orders?page=3"));
        assertEquals("GET /orders/{}", norm("GET /orders/42?expand=items"));
    }

    @Test
    void preservesHttpMethodPrefix() {
        // GET /orders and POST /orders are distinct endpoints with separate read/write profiles.
        assertNotEquals(norm("GET /orders"), norm("POST /orders"));
        assertEquals("POST /orders", norm("POST /orders"));
    }

    @Test
    void stripsTrailingSlash() {
        assertEquals(norm("GET /orders"), norm("GET /orders/"));
    }

    @Test
    void preservesSegmentsThatLookLikePathNames() {
        // Segments mixing digits and letters or short hex words are real route names
        // and must not be collapsed into placeholders.
        assertEquals("GET /api/v2/orders", norm("GET /api/v2/orders"));
        assertEquals("GET /face", norm("GET /face"));
        assertEquals("GET /added/beef", norm("GET /added/beef"));
    }

    @Test
    void replacesPureNumericSegmentsEvenWhenYearLike() {
        // 2024 and 2025 in /reports/2024/summary invoke the same handler method and belong
        // in the same endpoint bucket, whereas mixed alphanumeric segments like v2 or 2024q1
        // are preserved as route names.
        assertEquals("GET /reports/{}/summary", norm("GET /reports/2024/summary"));
        assertEquals(norm("GET /reports/2024/summary"), norm("GET /reports/2025/summary"));
    }

    @Test
    void normalizesPathsWithoutMethodPrefix() {
        assertEquals("/user/{}", norm("/user/123"));
        assertEquals("/", norm("/"));
    }

    @Test
    void handlesEmptyAndNullInput() {
        assertEquals("", norm(""));
        char[] buf = new char[64];
        assertEquals(0, UrlNormalizer.normalize(null, buf));
    }

    @Test
    void truncatesOverlongUrlsDeterministically() {
        StringBuilder sb = new StringBuilder("GET ");
        for (int i = 0; i < 500; i++) {
            sb.append("/segment").append(i);
        }
        String result = norm(sb.toString());
        assertEquals(result, norm(sb.toString()), "Truncation must be deterministic");
        assertEquals(true, result.length() <= UrlNormalizer.MAX_LENGTH);
    }
}
