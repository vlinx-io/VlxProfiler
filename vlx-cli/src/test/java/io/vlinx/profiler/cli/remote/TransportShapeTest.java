package io.vlinx.profiler.cli.remote;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies human-readable target descriptions and unsupported-operation guidance across transports.
 *
 * <p>Direct reverse port forwarding is unsupported on raw {@code docker exec} and {@code kubectl},
 * so calling {@code forwardRemoteToLocal} directly must explain why and list workable alternatives
 * rather than throwing a bare {@link UnsupportedOperationException}.
 */
class TransportShapeTest {

    @Test
    void containerDescriptionDistinguishesDockerAndPodman() {
        assertTrue(new DockerTransport("web-1", "docker").describe().contains("docker"));
        assertTrue(new DockerTransport("web-1", "podman").describe().contains("podman"));
        assertTrue(new DockerTransport("web-1", "docker").describe().contains("web-1"));
    }

    @Test
    void podDescriptionIncludesNamespaceAndContainerWhenPresent() {
        String plain = new KubernetesTransport("orders-7f9", null, null, null).describe();
        assertTrue(plain.contains("orders-7f9"), plain);

        String full = new KubernetesTransport("orders-7f9", "prod", "app", null).describe();
        assertTrue(full.contains("prod/orders-7f9"), full);
        assertTrue(full.contains("app"), full);
    }

    @Test
    void containerPortForwardUnsupportedMessageExplainsAlternatives() {
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                () -> new DockerTransport("web-1", "docker").forwardRemoteToLocal(19871, 19871));
        // Explain concrete alternatives instead of merely saying unsupported.
        assertTrue(e.getMessage().contains("--network host"), e.getMessage());
        assertTrue(e.getMessage().contains("host.docker.internal"), e.getMessage());
        assertTrue(e.getMessage().contains("--pull"), e.getMessage());
    }

    @Test
    void podPortForwardUnsupportedMessageExplainsReversedDirection() {
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                () -> new KubernetesTransport("p", "ns", null, null)
                        .forwardRemoteToLocal(19871, 19871));
        assertTrue(e.getMessage().contains("port-forward"), e.getMessage());
        assertTrue(e.getMessage().contains("direction"),
                "kubectl port-forward only forwards local-to-Pod connections, opposite to what live sessions need; "
                        + "explaining the direction prevents users from trying kubectl port-forward in vain");
        assertTrue(e.getMessage().contains("--pull"), e.getMessage());
    }
}
