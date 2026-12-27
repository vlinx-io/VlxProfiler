package io.vlinx.profiler.agent.probe;

import java.net.InetSocketAddress;
import java.net.SocketAddress;

/**
 * Sockets probe: records low-level network socket reads and writes, grouped by normalized remote
 * host and port.
 *
 * <p>Payloads have the form {@code db-{}.internal:5432}. Ports are preserved verbatim while
 * numbered host prefixes are normalized; see {@link SocketAddressNormalizer}.
 *
 * <h2>Interception layer</h2>
 *
 * <p>Intercepts the two internal JDK socket implementations that perform actual network I/O rather
 * than {@code java.net.Socket} wrappers:
 *
 * <ul>
 *   <li>{@code sun.nio.ch.NioSocketImpl} -- backing {@code Socket.getInputStream().read()} and
 *       {@code getOutputStream().write()} via {@code read(byte[], int, int)} and
 *       {@code write(byte[], int, int)}.</li>
 *   <li>{@code sun.nio.ch.SocketChannelImpl} -- the NIO path used by Netty, modern HTTP clients,
 *       and most database drivers.</li>
 * </ul>
 *
 * <h2>How remote addresses are captured</h2>
 *
 * <p>Read and write methods only have {@code this}, while the remote address is stored in private
 * fields (and {@code SocketChannelImpl.getRemoteAddress()} acquires {@code stateLock}, which is
 * unacceptable on a hot path). Instead, the normalized remote address index is attached to
 * {@code this} during {@code connect}, so subsequent reads and writes only perform a lock-free
 * integer lookup. {@code connect} itself does not emit a read/write event.
 *
 * <h2>Accepted server sockets</h2>
 *
 * <p>A {@code SocketChannelImpl} produced by {@code accept} never passes through {@code connect},
 * so its attached payload remains empty; inbound request latency on server sockets is already
 * covered by the HTTP server probe.
 */
final class SocketsProbe implements Probe, ProbeRegistry.PrefixHinted,
        ProbeRegistry.BootstrapZoned {

    static final int EVENT_READ = 0;
    static final int EVENT_WRITE = 1;

    private static final String SOCKET_CHANNEL = "sun/nio/ch/SocketChannelImpl";
    private static final String SOCKET_IMPL = "sun/nio/ch/NioSocketImpl";

    @Override
    public String name() {
        return "sockets";
    }

    @Override
    public String displayName() {
        return "Sockets";
    }

    @Override
    public int payloadKind() {
        return ProbePayloadCache.KIND_ADDRESS;
    }

    @Override
    public String[] classPrefixes() {
        return new String[]{SOCKET_CHANNEL, SOCKET_IMPL};
    }

    @Override
    public boolean matchesClass(String internalClassName) {
        return SOCKET_CHANNEL.equals(internalClassName) || SOCKET_IMPL.equals(internalClassName);
    }

    @Override
    public InterceptPlan planFor(String internalClassName, String methodName, String descriptor,
                                 int access) {
        if (SOCKET_CHANNEL.equals(internalClassName)) {
            if ("connect".equals(methodName)
                    && "(Ljava/net/SocketAddress;)Z".equals(descriptor)) {
                return attachAddress(0);
            }
            if ("read".equals(methodName) && "(Ljava/nio/ByteBuffer;)I".equals(descriptor)) {
                return lookupPayload(EVENT_READ);
            }
            if ("write".equals(methodName) && "(Ljava/nio/ByteBuffer;)I".equals(descriptor)) {
                return lookupPayload(EVENT_WRITE);
            }
            return null;
        }
        if (SOCKET_IMPL.equals(internalClassName)) {
            if ("connect".equals(methodName)
                    && "(Ljava/net/SocketAddress;I)V".equals(descriptor)) {
                return attachAddress(0);
            }
            if ("read".equals(methodName) && "([BII)I".equals(descriptor)) {
                return lookupPayload(EVENT_READ);
            }
            if ("write".equals(methodName) && "([BII)V".equals(descriptor)) {
                return lookupPayload(EVENT_WRITE);
            }
            return null;
        }
        return null;
    }

    /**
     * Formats {@code host:port} from a {@link SocketAddress}.
     *
     * <p>Calls only {@code getHostString()} and {@code getPort()}. Crucially,
     * {@code getHostString()} <b>never performs a reverse DNS lookup</b>: it returns the hostname
     * if constructed with one or the IP literal otherwise, whereas {@code getHostName()} can block
     * for tens of milliseconds sending DNS packets on the application hot path.
     */
    @Override
    public String resolvePayload(Object source) {
        if (!(source instanceof InetSocketAddress)) {
            return null;
        }
        InetSocketAddress address = (InetSocketAddress) source;
        String host = address.getHostString();
        if (host == null) {
            return null;
        }
        return host + ":" + address.getPort();
    }

    private InterceptPlan attachAddress(int argIndex) {
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, EVENT_READ, -1, argIndex,
                InterceptPlan.ATTACH_STORE_RECEIVER);
    }

    private static InterceptPlan lookupPayload(int eventType) {
        return new InterceptPlan(InterceptPlan.KIND_PAYLOAD, eventType, -1, -1,
                InterceptPlan.ATTACH_LOOKUP);
    }
}
