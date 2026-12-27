package io.vlinx.profiler.snapshot;

import io.vlinx.profiler.protocol.VlxFormat;

/**
 * Entry in the snapshot section directory table describing the file offset and lengths of one section.
 *
 * @param type         section type ID, see {@link VlxFormat}
 * @param compression  compression codec: 0 = uncompressed, 1 = deflate
 * @param offset       byte offset in the file where section data starts
 * @param storedLength compressed byte length stored on disk
 * @param rawLength    uncompressed byte length (equal to {@code storedLength} when uncompressed)
 * @param elementCount number of records in this section, enabling array preallocation on read
 */
public record SectionEntry(
        int type,
        int compression,
        long offset,
        long storedLength,
        long rawLength,
        long elementCount) {

    public boolean isCompressed() {
        return compression == VlxFormat.COMPRESSION_DEFLATE;
    }
}
