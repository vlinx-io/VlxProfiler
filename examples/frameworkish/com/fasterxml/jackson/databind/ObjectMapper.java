package com.fasterxml.jackson.databind;

import java.lang.reflect.Method;

/**
 * Simulated Jackson serializer. Its purpose is to <b>call back</b> into business code.
 *
 * <p>Folding should collapse only the framework segment itself and expand again when the
 * framework calls back into application code; otherwise it would look as if all
 * serialization cost lives inside Jackson, when half of it is actually your own
 * {@code render} method.
 */
public final class ObjectMapper {

    public long writeValue(Object target, long amount) {
        long escaped = 0;
        for (int i = 0; i < 9000; i++) {
            escaped += (amount + i) & 31;
        }
        try {
            Method render = target.getClass().getMethod("render", long.class);
            return (long) render.invoke(target, amount) + escaped;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
