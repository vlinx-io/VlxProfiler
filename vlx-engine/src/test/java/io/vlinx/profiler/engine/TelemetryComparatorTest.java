package io.vlinx.profiler.engine;

import io.vlinx.profiler.snapshot.TelemetrySeries;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link TelemetryComparator} multi-snapshot summaries and absent-channel handling.
 */
class TelemetryComparatorTest {

    private static TelemetrySeries series(int[] channels, long[][] values) {
        long[][] times = new long[channels.length][];
        for (int i = 0; i < channels.length; i++) {
            times[i] = new long[values[i].length];
            for (int j = 0; j < values[i].length; j++) {
                times[i][j] = j * 1_000_000_000L;
            }
        }
        return new TelemetrySeries(channels, times, values);
    }

    @Test
    void comparesThreeSnapshotsSimultaneously() {
        List<TelemetrySeries> all = List.of(
                series(new int[]{5}, new long[][]{{10, 12, 13}}),
                series(new int[]{5}, new long[][]{{10, 14, 18}}),
                series(new int[]{5}, new long[][]{{20, 30, 41}}));

        List<TelemetryComparator.ChannelComparison> result =
                TelemetryComparator.compare(all, new int[]{5});

        assertEquals(1, result.size());
        TelemetryComparator.ChannelComparison threadChannel = result.get(0);
        assertEquals(5, threadChannel.channelId());
        assertEquals(3, threadChannel.stats().size());

        assertEquals(13, threadChannel.stats().get(0).by(TelemetryComparator.Measure.LAST));
        assertEquals(18, threadChannel.stats().get(1).by(TelemetryComparator.Measure.LAST));
        assertEquals(41, threadChannel.stats().get(2).by(TelemetryComparator.Measure.LAST));

        assertEquals(10, threadChannel.stats().get(0).min());
        assertEquals(13, threadChannel.stats().get(0).max());
        assertEquals((10 + 12 + 13) / 3, threadChannel.stats().get(0).avg());
        assertEquals(10, threadChannel.stats().get(0).first());
        assertEquals(3, threadChannel.stats().get(0).pointCount());
    }

    @Test
    void marksUnrecordedChannelAsAbsentRatherThanZero() {
        List<TelemetrySeries> all = List.of(
                series(new int[]{0, 5}, new long[][]{{100, 200}, {8, 9}}),
                series(new int[]{5}, new long[][]{{8, 11}}));

        List<TelemetryComparator.ChannelComparison> result = TelemetryComparator.compare(all, null);

        TelemetryComparator.ChannelComparison heap = byId(result, 0);
        assertTrue(heap.stats().get(0).present());
        assertFalse(heap.stats().get(1).present(), "Second snapshot did not record channel 0");
        assertEquals(0, heap.stats().get(1).pointCount());

        TelemetryComparator.ChannelComparison threads = byId(result, 5);
        assertTrue(threads.stats().get(0).present());
        assertTrue(threads.stats().get(1).present());
    }

    @Test
    void omitsChannelsAbsentFromAllSnapshots() {
        List<TelemetrySeries> all = List.of(
                series(new int[]{5}, new long[][]{{1}}),
                series(new int[]{5}, new long[][]{{2}}));

        List<TelemetryComparator.ChannelComparison> result =
                TelemetryComparator.compare(all, new int[]{5, 11});

        assertEquals(1, result.size(), "Channel 11 has no data in any snapshot");
        assertEquals(5, result.get(0).channelId());
    }

    @Test
    void invalidMeasureNameListsSupportedOptions() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TelemetryComparator.Measure.parse("median", TelemetryComparator.Measure.LAST));
        assertTrue(e.getMessage().contains("min"), e.getMessage());
        assertEquals(TelemetryComparator.Measure.LAST,
                TelemetryComparator.Measure.parse(null, TelemetryComparator.Measure.LAST));
    }

    private static TelemetryComparator.ChannelComparison byId(
            List<TelemetryComparator.ChannelComparison> list, int id) {
        for (TelemetryComparator.ChannelComparison c : list) {
            if (c.channelId() == id) {
                return c;
            }
        }
        throw new AssertionError("Channel " + id + " not found in comparison result");
    }
}
