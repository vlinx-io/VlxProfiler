package io.vlinx.profiler.server.api;

import io.vlinx.profiler.engine.AggregationLevel;
import io.vlinx.profiler.engine.CallTree;
import io.vlinx.profiler.protocol.WireFormat;
import io.vlinx.profiler.protocol.WireWriter;
import io.vlinx.profiler.snapshot.MethodTable;

/**
 * Serializes a Call Tree into the binary wire format. The JSON counterpart lives in
 * {@code CpuApi.writeNodes}; both formats emit nodes in identical order because they share the
 * single traversal in {@link CpuApi#walkNodes}.
 *
 * <p>The output uses a columnar layout: each of the seven fields occupies its own contiguous
 * section. Grouping values by column has two benefits: values in the same column have similar
 * magnitudes so varint encoding packs more tightly, and the frontend decodes directly into seven
 * typed arrays without allocating hundreds of thousands of per-node objects first.
 *
 * <p>The JSON {@code id} field has no dedicated column because it equals the node's array index;
 * transmitting it would just duplicate the index. The frontend reconstructs it by index (see
 * {@link WireFormat#NODE_ID_IS_INDEX}).
 */
final class TreeWire {

    private TreeWire() {
    }

    static byte[] write(CallTree tree, MethodTable methods, TreeQuery query, boolean[] keep) {
        int n = tree.nodeCount();
        WireWriter w = new WireWriter();
        w.beginPayload(WireFormat.PAYLOAD_CALL_TREE);
        w.u64(WireFormat.SEC_TOTAL_WEIGHT, tree.totalTime());
        w.bool(WireFormat.SEC_FILTERED, query.methodFilter().isActive());
        w.bool(WireFormat.SEC_VIEW_FILTERED, query.viewFilter().isActive());

        final int colName = w.uvarintColumn(WireFormat.SEC_NODE_NAME, n);
        final int colSig = w.uvarintColumn(WireFormat.SEC_NODE_SIG, n);
        final int colCls = w.uvarintColumn(WireFormat.SEC_NODE_CLS, n);
        final int colParent = w.zvarintColumn(WireFormat.SEC_NODE_PARENT, n);
        final int colTotal = w.uvarintColumn(WireFormat.SEC_NODE_TOTAL, n);
        final int colSelf = w.uvarintColumn(WireFormat.SEC_NODE_SELF, n);
        final int colCount = w.uvarintColumn(WireFormat.SEC_NODE_COUNT, n);

        final boolean byMethod = tree.level() == AggregationLevel.METHOD;
        if (byMethod) {
            // The same method often appears along many call paths in the tree. Without this cache,
            // every node visit would replace slashes with dots in the class name and concatenate it
            // with the method name, which would otherwise dominate allocation on this path.
            w.prepareMethodCache(methods.size());
        }

        CpuApi.walkNodes(tree, query, keep, (node, id, parent) -> {
            int key = tree.keyOf(node);
            if (byMethod) {
                int nameId = w.cachedMethodName(key);
                if (nameId < 0) {
                    nameId = w.intern(methods.dottedClassName(key) + "." + methods.methodName(key));
                    w.putMethodName(key, nameId);
                }
                int sigId = w.cachedMethodSig(key);
                if (sigId < 0) {
                    sigId = w.intern(methods.signature(key));
                    w.putMethodSig(key, sigId);
                }
                int clsId = w.cachedMethodCls(key);
                if (clsId < 0) {
                    clsId = w.intern(methods.dottedClassName(key));
                    w.putMethodCls(key, clsId);
                }
                w.push(colName, nameId);
                w.push(colSig, sigId);
                w.push(colCls, clsId);
            } else {
                String label = tree.label(node);
                w.push(colName, w.intern(label));
                w.push(colSig, w.intern(""));
                w.push(colCls, w.intern(tree.level() == AggregationLevel.CLASS ? label : ""));
            }
            w.push(colParent, parent);
            w.push(colTotal, tree.totalTime(node));
            w.push(colSelf, tree.selfTime(node));
            w.push(colCount, tree.sampleCount(node));
        });
        return w.toByteArray();
    }
}
