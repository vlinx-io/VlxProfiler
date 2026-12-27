package io.vlinx.profiler.agent.probe;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Redis probe: records round-trip command latency grouped by {@code <COMMAND> <key-template>}.
 *
 * <p>Payloads have the form {@code GET user:{}}: command name first, followed by the normalized
 * key (see {@link RedisKeyNormalizer}). Both parts are essential -- command name alone merges all
 * key namespaces together, while key alone merges {@code GET} and {@code SETEX} on the same key.
 *
 * <h2>Interception layer and why {@code sendCommand} is not timed directly</h2>
 *
 * <p>Although Jedis routes all commands through {@code Connection.sendCommand}, inspecting its
 * bytecode shows that <b>it only writes bytes into an output buffer without flushing or reading the
 * reply</b>. Timing {@code sendCommand} measures a sub-microsecond memory copy rather than Redis
 * round-trip latency. The actual network round trip occurs in {@code getStatusCodeReply()},
 * {@code getBulkReply()}, and sibling reply readers, which flush the buffer and block awaiting the
 * server response.
 *
 * <p>We therefore use a two-step attach/lookup pattern analogous to JDBC {@code PreparedStatement}:
 *
 * <ol>
 *   <li>On {@code sendCommand}, format {@code "<COMMAND> <key>"} and attach the normalized payload
 *       index to the {@code Connection} instance without emitting an event.</li>
 *   <li>On {@code getXxxReply()} (and {@code getOne()} in Jedis 4+), look up the attached payload
 *       index on the {@code Connection} and measure the blocking round trip.</li>
 * </ol>
 *
 * <p>For Lettuce, synchronous API calls block inside {@code Futures.awaitOrCancel}, which we
 * intercept directly with the {@code RedisFuture} command argument.
 *
 * <h2>Supported Jedis major versions</h2>
 *
 * <p>Supports Jedis 2, 3, and 4+, intercepting the single terminal {@code sendCommand} sink method
 * in each generation:
 *
 * <ul>
 *   <li>Jedis 2: {@code sendCommand(Protocol.Command, byte[]...)} returns {@code Connection};
 *       attach to the return value.</li>
 *   <li>Jedis 3: {@code sendCommand(ProtocolCommand, byte[]...)} returns {@code void};
 *       attach to {@code this}.</li>
 *   <li>Jedis 4+: all overloads pack arguments into {@code CommandArguments} and delegate to
 *       {@code sendCommand(CommandArguments)}; attach to {@code this}, and also intercept
 *       {@code getOne()} used by {@code executeCommand}.</li>
 * </ul>
 *
 * <h2>Known limitations</h2>
 *
 * <p>First, <b>pipelines and transactions</b> issue multiple {@code sendCommand} calls before
 * reading replies in bulk, so the single slot on {@code Connection} retains only the last command.
 *
 * <p>Second, <b>multi-key commands</b> format only the first key plus a count suffix
 * (e.g. {@code MGET user:{} +3}) to expose batch arity without exploding template cardinality.
 */
final class RedisProbe implements Probe, ProbeRegistry.PrefixHinted {

    static final int EVENT_COMMAND = 0;
    static final int EVENT_CONNECTION = 1;

    /** Cap on the {@code +N} extra-key count suffix for multi-key commands. */
    private static final int MAX_EXTRA_KEYS = 9999;

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public String displayName() {
        return "Redis";
    }

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_REDIS;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{"redis/clients/jedis/", "io/lettuce/core/"};
    }

    /**
     * Matches only the exact target classes rather than everything under {@code io/lettuce/core/}
     * (which contains over a thousand classes that would otherwise be parsed during class loading).
     */
    @Override
    public boolean matchesClass(String internalClassName) {
        return isJedisConnection(internalClassName)
                || isJedisFacade(internalClassName)
                || isJedisPool(internalClassName)
                || isLettuceSyncGate(internalClassName);
    }

    /** Jedis underlying socket connection handling command writes and reply reads. */
    private static boolean isJedisConnection(String internalClassName) {
        return "redis/clients/jedis/Connection".equals(internalClassName);
    }

    /** {@code Jedis} / {@code BinaryJedis}: pooled client facade whose {@code close()} returns it to the pool. */
    private static boolean isJedisFacade(String internalClassName) {
        return "redis/clients/jedis/Jedis".equals(internalClassName)
                || "redis/clients/jedis/BinaryJedis".equals(internalClassName);
    }

    private static boolean isJedisPool(String internalClassName) {
        return "redis/clients/jedis/JedisPool".equals(internalClassName);
    }

    /** Lettuce blocking synchronization point for synchronous Redis commands. */
    private static boolean isLettuceSyncGate(String internalClassName) {
        return "io/lettuce/core/internal/Futures".equals(internalClassName)
                || "io/lettuce/core/LettuceFutures".equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        // Abstract and native methods have no bytecode body to instrument.
        if ((access & 0x0400) != 0 || (access & 0x0100) != 0) {
            return null;
        }
        // Skip bridge and synthetic methods so delegating bridges do not double-register control
        // objects (which would leave an unclosed duplicate entry reported as a leak).
        if ((access & 0x0040) != 0 || (access & 0x1000) != 0) {
            return null;
        }

        if (isJedisConnection(internalClassName)) {
            return planForJedisConnection(methodName, descriptor);
        }
        if (isJedisFacade(internalClassName)) {
            // Track pooled Jedis resource close() so unreturned connections surface as pool leaks.
            if ("close".equals(methodName) && "()V".equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_CONTROL_CLOSE, EVENT_CONNECTION, -1,
                        RECEIVER_ARG);
            }
            return null;
        }
        if (isJedisPool(internalClassName)) {
            // Match only the typed Jedis return descriptor (skipping the erased Object bridge on Pool).
            if ("getResource".equals(methodName)
                    && "()Lredis/clients/jedis/Jedis;".equals(descriptor)) {
                return new InterceptPlan(InterceptPlan.KIND_CONTROL_OPEN, EVENT_CONNECTION, -1,
                        RECEIVER_ARG);
            }
            return null;
        }
        if (isLettuceSyncGate(internalClassName) && "awaitOrCancel".equals(methodName)
                && descriptor.startsWith("(Lio/lettuce/core/RedisFuture;")) {
            // Synchronous Lettuce API calls block here; argument 0 is the RedisFuture command.
            // Reentrancy depth prevents double-counting when LettuceFutures delegates to internal.Futures.
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_COMMAND, -1, 0);
        }
        return null;
    }

    /** Jedis 2: {@code sendCommand(Protocol.Command, byte[]...)} returning {@code Connection}. */
    private static final String SEND_DESC_V2 =
            "(Lredis/clients/jedis/Protocol$Command;[[B)Lredis/clients/jedis/Connection;";
    /** Jedis 3: {@code sendCommand(ProtocolCommand, byte[]...)} returning {@code void}. */
    private static final String SEND_DESC_V3 =
            "(Lredis/clients/jedis/commands/ProtocolCommand;[[B)V";
    /** Jedis 4+: {@code sendCommand(CommandArguments)} returning {@code void}. */
    private static final String SEND_DESC_V4 = "(Lredis/clients/jedis/CommandArguments;)V";

    private static InterceptPlan planForJedisConnection(String methodName, String descriptor) {
        // Command write: attach "<COMMAND> <key>" to the Connection without recording an event.
        // Intercept only the terminal sink overload per Jedis generation so delegating String...
        // overloads do not attach twice.
        if ("sendCommand".equals(methodName)) {
            if (SEND_DESC_V2.equals(descriptor)) {
                // Return value is the Connection itself; attach to return value
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_COMMAND, -1, 0,
                        InterceptPlan.ATTACH_STORE_OBJECT, 1);
            }
            if (SEND_DESC_V3.equals(descriptor)) {
                // Returns void; attach to receiver (Connection) with command at arg 0 and keys at arg 1
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_COMMAND, -1, 0,
                        InterceptPlan.ATTACH_STORE_RECEIVER, 1);
            }
            if (SEND_DESC_V4.equals(descriptor)) {
                // Attach to receiver (Connection); command and keys are inside CommandArguments at arg 0
                return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_COMMAND, -1, 0,
                        InterceptPlan.ATTACH_STORE_RECEIVER);
            }
            return null;
        }
        // Reply read: flushes and blocks for the server reply, measuring true round-trip latency.
        // Looks up the payload previously attached to this Connection. Includes Jedis 4 getOne()
        // (used by executeCommand); nested calls such as getBulkReply -> getBinaryBulkReply are
        // deduplicated by per-probe reentrancy depth.
        if (isReplyReader(methodName, descriptor)
                || ("getOne".equals(methodName) && "()Ljava/lang/Object;".equals(descriptor))) {
            return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_COMMAND, -1, -1,
                    InterceptPlan.ATTACH_LOOKUP);
        }
        return null;
    }

    /** Matches {@code HttpClientProbe.RECEIVER_ARG}: extract payload from {@code this}. */
    private static final int RECEIVER_ARG = -2;

    /** Pre-allocated constant descriptions for pool borrow/return events to avoid hot-path concatenation. */
    private static final String BORROW = "Borrow connection from pool";
    private static final String RETURN = "Return connection to pool";

    /** Checks whether a method is a zero-argument {@code get*Reply()} reader on {@code Connection}. */
    private static boolean isReplyReader(String methodName, String descriptor) {
        return methodName.startsWith("get") && methodName.endsWith("Reply")
                && descriptor.startsWith("()");
    }

    /**
     * Builds a command payload string from Jedis command arguments across Jedis 2, 3, and 4+:
     *
     * <ul>
     *   <li>Jedis 2 &amp; 3: {@code first} is a {@code Protocol.Command} enum or
     *       {@code ProtocolCommand} instance, and {@code second} is {@code byte[][]} whose first
     *       element is typically the key.</li>
     *   <li>Jedis 4+: {@code first} is {@code CommandArguments} containing both the command and
     *       its arguments, while {@code second} is {@code null}.</li>
     * </ul>
     */
    @Override
    public String resolvePayload(Object first, Object second) {
        if (first == null) {
            return null;
        }
        if (COMMAND_ARGUMENTS.equals(first.getClass().getName())) {
            return describeCommandArguments(first);
        }
        String command = commandName(first);
        if (command == null) {
            return null;
        }
        if (!(second instanceof byte[][])) {
            return command;
        }
        byte[][] args = (byte[][]) second;
        if (args.length == 0 || args[0] == null || !firstArgIsKey(command)) {
            return command;
        }
        return describe(command, new String(args[0], StandardCharsets.UTF_8), args.length - 1);
    }

    /** Formats {@code <COMMAND> <key>} with an optional {@code +N} suffix for multi-key commands. */
    private static String describe(String command, String key, int extraArgs) {
        if (extraArgs <= 0 || !isMultiKey(command)) {
            return command + " " + key;
        }
        return command + " " + key + " +" + Math.min(extraArgs, MAX_EXTRA_KEYS);
    }

    /** Jedis 4+ {@code CommandArguments} class name. */
    private static final String COMMAND_ARGUMENTS = "redis.clients.jedis.CommandArguments";

    /**
     * Extracts the Redis command name from an {@link Enum} ({@code Protocol.Command}) or any
     * {@code ProtocolCommand}/{@code Rawable} implementation via {@code getRaw()}.
     */
    private static String commandName(Object command) {
        if (command instanceof Enum) {
            return ((Enum<?>) command).name();
        }
        Method getRaw = RAWABLE_GET_RAW.get(command.getClass());
        if (getRaw == PayloadAccessors.NONE) {
            return null;
        }
        try {
            Object raw = getRaw.invoke(command);
            return raw instanceof byte[] ? new String((byte[]) raw, StandardCharsets.UTF_8) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Formats a command payload from Jedis 4+ {@code CommandArguments} (which implements
     * {@code Iterable<Rawable>} with the command at element 0 followed by arguments).
     */
    private static String describeCommandArguments(Object args) {
        if (!(args instanceof Iterable)) {
            return null;
        }
        String command = null;
        String key = null;
        int extraArgs = 0;
        for (Object element : (Iterable<?>) args) {
            if (command == null) {
                command = commandName(element);
                if (command == null) {
                    return null;
                }
            } else if (key == null) {
                key = rawText(element);
            } else {
                extraArgs++;
            }
        }
        if (command == null) {
            return null;
        }
        if (key == null || !firstArgIsKey(command)) {
            return command;
        }
        return describe(command, key, extraArgs);
    }

    /** Decodes UTF-8 text from a Jedis {@code Rawable}, or returns {@code null} on failure. */
    private static String rawText(Object rawable) {
        if (rawable == null) {
            return null;
        }
        Method getRaw = RAWABLE_GET_RAW.get(rawable.getClass());
        if (getRaw == PayloadAccessors.NONE) {
            return null;
        }
        try {
            Object raw = getRaw.invoke(rawable);
            return raw instanceof byte[] ? new String((byte[]) raw, StandardCharsets.UTF_8) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Per-class cache for {@code redis.clients.jedis.args.Rawable#getRaw()}, resolved from the
     * public {@code Rawable} interface rather than package-private implementation classes.
     */
    private static final ClassValue<Method> RAWABLE_GET_RAW = new ClassValue<Method>() {
        @Override
        protected Method computeValue(Class<?> type) {
            try {
                Class<?> rawable = Class.forName("redis.clients.jedis.args.Rawable", false,
                        type.getClassLoader());
                if (!rawable.isAssignableFrom(type)) {
                    return PayloadAccessors.NONE;
                }
                return rawable.getMethod("getRaw");
            } catch (Throwable t) {
                return PayloadAccessors.NONE;
            }
        }
    };

    /**
     * Returns {@code true} only for commands whose trailing arguments are additional keys rather
     * than values or TTL arguments (preventing {@code SET user:1 val} or {@code SETEX s:1 60 tok}
     * from displaying misleading {@code +1}/{@code +2} batch key counts).
     */
    private static boolean isMultiKey(String command) {
        switch (command) {
            case "MGET":
            case "MSET":
            case "MSETNX":
            case "DEL":
            case "UNLINK":
            case "EXISTS":
            case "TOUCH":
            case "WATCH":
            case "SUNION":
            case "SINTER":
            case "SDIFF":
            case "PFCOUNT":
            case "PFMERGE":
            case "BITOP":
                return true;
            default:
                return false;
        }
    }

    /**
     * Resolves payloads for Lettuce commands (via side-effect-free {@code getType()} and
     * {@code getArgs().getFirstEncodedKey()}) as well as Jedis pool borrow/return events.
     */
    @Override
    public String resolvePayload(Object source) {
        if (source == null) {
            return null;
        }
        // JedisPool borrow and Jedis close also pass through here when resolving receiver payloads.
        String className = source.getClass().getName();
        if (className.startsWith("redis.clients.jedis.")) {
            return className.endsWith("Pool") ? BORROW : RETURN;
        }
        String command = lettuceCommandName(source);
        if (command == null) {
            return null;
        }
        if (!firstArgIsKey(command)) {
            return command;
        }
        String key = lettuceFirstKey(source);
        return key == null ? command : command + " " + key;
    }

    private static String lettuceCommandName(Object command) {
        try {
            Method getType = command.getClass().getMethod("getType");
            Object type = getType.invoke(command);
            if (type == null) {
                return null;
            }
            // ProtocolKeyword (implemented by CommandType) exposes name()
            Method name = type.getClass().getMethod("name");
            Object value = name.invoke(type);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String lettuceFirstKey(Object command) {
        try {
            Method getArgs = command.getClass().getMethod("getArgs");
            Object args = getArgs.invoke(command);
            if (args == null) {
                return null;
            }
            Method firstKey = args.getClass().getMethod("getFirstEncodedKey");
            Object buffer = firstKey.invoke(args);
            if (!(buffer instanceof ByteBuffer)) {
                return null;
            }
            ByteBuffer bytes = (ByteBuffer) buffer;
            byte[] copy = new byte[bytes.remaining()];
            bytes.duplicate().get(copy);
            return new String(copy, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Returns whether the command's first argument is a Redis key safe to record.
     *
     * <p><b>Critical for credential hygiene:</b> {@code AUTH} (and {@code HELLO} with auth
     * credentials) pass passwords in argument 0, which key normalization would not redact because
     * alphanumeric passwords look like static namespaces. Commands whose first argument is a DB
     * index, channel, Lua script, or server subcommand ({@code SELECT}, {@code SUBSCRIBE},
     * {@code EVAL}, {@code CONFIG}, etc.) are also excluded to avoid noise.
     */
    private static boolean firstArgIsKey(String command) {
        switch (command) {
            case "AUTH":
            case "HELLO":
            case "SELECT":
            case "ECHO":
            case "SUBSCRIBE":
            case "UNSUBSCRIBE":
            case "PSUBSCRIBE":
            case "PUNSUBSCRIBE":
            case "PUBLISH":
            case "EVAL":
            case "EVALSHA":
            case "SCRIPT":
            case "CONFIG":
            case "CLIENT":
            case "CLUSTER":
            case "ACL":
            case "MIGRATE":
            case "INFO":
            case "SLAVEOF":
            case "REPLICAOF":
                return false;
            default:
                return true;
        }
    }

    /**
     * Formats {@code redis://host:port} for a pooled Jedis connection so leak diagnostics identify
     * which Redis endpoint leaked.
     */
    @Override
    public String describeControlObject(Object controlObject) {
        if (controlObject == null) {
            return null;
        }
        try {
            Method getClient = controlObject.getClass().getMethod("getClient");
            Object client = getClient.invoke(controlObject);
            if (client != null) {
                Method host = client.getClass().getMethod("getHost");
                Method port = client.getClass().getMethod("getPort");
                return "redis://" + host.invoke(client) + ":" + port.invoke(client);
            }
        } catch (Throwable ignored) {
            // Fall back to class name if reflective inspection fails
        }
        return controlObject.getClass().getName();
    }
}
