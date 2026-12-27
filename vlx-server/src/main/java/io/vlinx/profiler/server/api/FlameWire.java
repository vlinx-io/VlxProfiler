package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.AggregationLevel;
import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.engine.FlameGraph;
import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.protocol.WireWriter;
import io.vlinx.profiler.snapshot.MethodTable;

/**
 * Encodes a Flame Graph in binary wire format. Mirrors {@code CpuApi.flame} so both formats emit
 * the exact same rectangle sequence: the full-width synthetic root frame first, followed by all
 * engine rectangles in order.
 */
final class FlameWire {

    private FlameWire() {
    }

    static byte[] write(FlameGraph flame, CallTree tree, MethodTable methods) {
        int n = flame.rectCount();
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_FLAME);
        w.u64(WireFormat.SEC_TOTAL_WEIGHT, flame.totalWidth());
        w.u64(WireFormat.SEC_MAX_DEPTH, CpuApi.flameMaxDepth(flame));

        int colDepth = w.uvarintColumn(WireFormat.SEC_FRAME_DEPTH, n + 1);
        int colStart = w.uvarintColumn(WireFormat.SEC_FRAME_START, n + 1);
        int colWidth = w.uvarintColumn(WireFormat.SEC_FRAME_WIDTH, n + 1);
        int colName = w.uvarintColumn(WireFormat.SEC_FRAME_NAME, n + 1);
        int colNode = w.zvarintColumn(WireFormat.SEC_FRAME_NODE, n + 1);

        // Emit the synthetic root frame first to match the JSON representation
        w.push(colDepth, 0);
        w.push(colStart, 0);
        w.push(colWidth, flame.totalWidth());
        w.push(colName, w.intern(CpuApi.FLAME_ROOT_LABEL));
        w.push(colNode, -1);

        boolean byMethod = tree.level() == AggregationLevel.METHOD;
        if (byMethod) {
            w.prepareMethodCache(methods.size());
        }
        for (int i = 0; i < n; i++) {
            int nameId;
            if (byMethod) {
                int key = flame.keyOf(i);
                nameId = w.cachedMethodName(key);
                if (nameId < 0) {
                    nameId = w.intern(methods.dottedClassName(key) + "." + methods.methodName(key));
                    w.putMethodName(key, nameId);
                }
            } else {
                nameId = w.intern(flame.labelOf(i));
            }
            w.push(colDepth, flame.depthOf(i) + 1);
            w.push(colStart, flame.startOf(i));
            w.push(colWidth, flame.widthOf(i));
            w.push(colName, nameId);
            w.push(colNode, flame.nodeOf(i));
        }
        return w.toByteArray();
    }
}
