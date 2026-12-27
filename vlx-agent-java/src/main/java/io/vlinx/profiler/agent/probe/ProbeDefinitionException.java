package io.vlinx.profiler.agent.probe;

/**
 * Thrown when a custom probe definition contains a syntax or validation error, carrying the exact
 * file/line or CLI option location where the error occurred.
 *
 * <p>Clear diagnostics matter because a misconfigured probe that silently fails to load looks
 * indistinguishable in the UI from a valid probe that simply observed zero calls.
 */
public final class ProbeDefinitionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String where;

    public ProbeDefinitionException(String where, String message) {
        super(where == null || where.isEmpty() ? message : where + ": " + message);
        this.where = where == null ? "" : where;
    }

    /** Source location of the error, e.g. {@code probes.yaml line 7}. */
    public String where() {
        return where;
    }
}
