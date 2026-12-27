package io.vlinx.profiler.protocol;

/**
 * Binary HTTP wire format constants for Call Tree and Flame Graph payloads.
 *
 * <p>Shared contract between the Java server writer and the TypeScript frontend decoder in
 * {@code vlx-web/src/api/wire.ts}. Both sides must stay synchronized when constants change;
 * see {@code docs/wire-format.md} for the full specification.
 *
 * <h2>Rationale</h2>
 *
 * <p>In JSON Call Tree responses, every node repeats full method names, descriptors, and class
 * names verbatim -- writing identical strings hundreds of times across trees with hundreds of
 * thousands of nodes. The binary wire format interns all strings into a shared pool referenced
 * by integer index and encodes numeric columns with varints. JSON remains the default HTTP
 * representation unless binary is requested via {@code Accept}; see {@code docs/http-api.md}.
 *
 * <h2>Binary Layout</h2>
 *
 * <pre>
 *   +------------------------------------+  0
 *   | Header (16 bytes)                  |
 *   +------------------------------------+  16
 *   | Section descriptor table (12 B ea) |   sectionCount entries
 *   +------------------------------------+  16 + 12 * sectionCount
 *   | Section bodies                     |   Ordered identically to descriptor table
 *   +------------------------------------+  EOF
 * </pre>
 *
 * <p>Header (16 bytes):
 *
 * <pre>
 *   0..3    Magic bytes 'V' 'L' 'X' 'W'
 *   4       Major version (u8)
 *   5       Minor version (u8)
 *   6..7    Payload type (u16 little-endian)
 *   8..11   Section count (u32 little-endian)
 *   12..15  Reserved (0)
 * </pre>
 *
 * <p>Section descriptor (12 bytes per entry):
 *
 * <pre>
 *   0..3    Section ID (u32 little-endian)
 *   4..7    Encoding kind (u32 little-endian)
 *   8..11   Section body byte length (u32 little-endian)
 * </pre>
 *
 * <h2>Versioning and Compatibility</h2>
 *
 * <p>A major version change indicates an incompatible layout that readers must reject outright.
 * A minor version change indicates additive sections only: readers pick the section IDs they
 * recognize and <b>skip unknown sections using their declared byte lengths</b>.
 *
 * <p>Conversely, readers must verify that required sections exist and report missing sections
 * explicitly rather than treating omitted sections as empty trees.
 *
 * <h2>Byte Order: Little-Endian</h2>
 *
 * <p>All fixed-width fields are little-endian because both the JVM server and browser clients
 * run predominantly on little-endian CPUs (x86-64 and ARM64), avoiding byte-swapping in
 * {@code ByteBuffer.order(LITTLE_ENDIAN)} and {@code DataView(..., true)} and remaining
 * compatible with zero-copy {@code Uint32Array} views.
 *
 * <p>Variable-length integers (varints) are endian-neutral 7-bit little-endian groups matching
 * {@link VarInt}.
 */
public final class WireFormat {

    private WireFormat() {
    }

    /** 4-byte magic header: {@code VLXW}. */
    public static final byte MAGIC_0 = 'V';
    public static final byte MAGIC_1 = 'L';
    public static final byte MAGIC_2 = 'X';
    public static final byte MAGIC_3 = 'W';

    /** Current wire version. Major bumps break compatibility; minor bumps only add sections. */
    public static final int VERSION_MAJOR = 1;
    public static final int VERSION_MINOR = 0;

    /** Fixed header size in bytes. */
    public static final int HEADER_SIZE = 16;
    /** Byte size of each section descriptor entry. */
    public static final int SECTION_ENTRY_SIZE = 12;

    /** HTTP {@code Content-Type} and {@code Accept} media type for binary wire responses. */
    public static final String CONTENT_TYPE = "application/vnd.vlinx.vlxwire";
    /** HTTP response header exposing the wire version without inspecting payload bytes. */
    public static final String VERSION_HEADER = "X-Vlx-Wire-Version";

    // ---- Payload types ----
    // Published IDs are immutable; append new payload types at the end.

    /** Call Tree payload for {@code /cpu/tree}, {@code /instrument/tree}, and {@code /alloc/tree}. */
    public static final int PAYLOAD_CALL_TREE = 1;
    /** Flame Graph payload for {@code /cpu/flame}, {@code /instrument/flame}, and {@code /alloc/flame}. */
    public static final int PAYLOAD_FLAME = 2;

    // ---- Section encodings ----

    /** Raw uninterpreted byte slice reserved for future custom sections. */
    public static final int ENC_RAW = 0;
    /** Single 64-bit integer encoded as 8 little-endian bytes. */
    public static final int ENC_U64 = 1;
    /** Single boolean encoded as 1 byte ({@code 0} = false, {@code 1} = true). */
    public static final int ENC_BOOL = 2;
    /** String pool: varint entry count followed by {@code (varint byteLength, UTF-8 bytes)} per entry. */
    public static final int ENC_STRINGS = 3;
    /** Unsigned varint column: varint element count followed by unsigned varint elements. */
    public static final int ENC_UVARINT = 4;
    /** Signed zigzag varint column: varint element count followed by zigzag-encoded varint elements. */
    public static final int ENC_ZVARINT = 5;

    // ---- Section IDs ----
    // Globally unique across payload types so section IDs are self-identifying without consulting payloadType first.

    /** Total weight across the view (present in both Call Tree and Flame Graph payloads). */
    public static final int SEC_TOTAL_WEIGHT = 1;
    /** Whether Method Filters were applied (Call Tree only). */
    public static final int SEC_FILTERED = 2;
    /** Whether view-level filtering was applied (Call Tree only). */
    public static final int SEC_VIEW_FILTERED = 3;
    /** Maximum stack depth in the Flame Graph (Flame Graph only). */
    public static final int SEC_MAX_DEPTH = 4;

    /** Shared string pool section used by both Call Tree and Flame Graph payloads. */
    public static final int SEC_STRINGS = 10;

    // Call Tree parallel node columns; all columns share identical length equal to the node count.
    /** String pool index of each node's display name. */
    public static final int SEC_NODE_NAME = 11;
    /** String pool index of each node's method signature. */
    public static final int SEC_NODE_SIG = 12;
    /** String pool index of each node's class name. */
    public static final int SEC_NODE_CLS = 13;
    /** Parent node index, or {@code -1} for root nodes (zigzag signed encoding). */
    public static final int SEC_NODE_PARENT = 14;
    /** Inclusive (total) time or bytes for each node. */
    public static final int SEC_NODE_TOTAL = 15;
    /** Exclusive (self) time or bytes for each node. */
    public static final int SEC_NODE_SELF = 16;
    /** Sample count or exact invocation count on each node. */
    public static final int SEC_NODE_COUNT = 17;

    // Flame Graph parallel frame columns; all columns share identical length equal to the frame bar count.
    /** Depth level of each flame frame bar. */
    public static final int SEC_FRAME_DEPTH = 20;
    /** Left start offset of each flame bar in weight units (not pixels). */
    public static final int SEC_FRAME_START = 21;
    /** Width of each flame bar in weight units (not pixels). */
    public static final int SEC_FRAME_WIDTH = 22;
    /** String pool index of each flame bar's label. */
    public static final int SEC_FRAME_NAME = 23;
    /** Corresponding Call Tree node index, or {@code -1} for the synthetic root bar (zigzag signed encoding). */
    public static final int SEC_FRAME_NODE = 24;

    /**
     * JSON {@code id} has no dedicated wire column because flattened Call Tree nodes are emitted
     * in contiguous {@code 0..N-1} array index order (see {@code CpuApi.writeNodes}); decoders
     * reconstruct {@code id} directly from the row index.
     */
    public static final boolean NODE_ID_IS_INDEX = true;
}
