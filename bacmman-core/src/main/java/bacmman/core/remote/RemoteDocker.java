package bacmman.core.remote;

import bacmman.core.DockerGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Connection to the docker daemon of a remote host: its socket is forwarded over ssh to a local socket, and a docker gateway talks to it as to a local daemon.
 * One connection per host is shared (by the image list of the training configuration, training and human-in-the-loop runs): the local socket path depends only on the host name.
 */
public class RemoteDocker {
    static final Logger logger = LoggerFactory.getLogger(RemoteDocker.class);
    static final Map<String, RemoteDocker> CONNECTIONS = new HashMap<>();
    final RemoteHost host;
    final RemoteHost.Tunnel tunnel;
    final DockerGateway gateway;

    RemoteDocker(RemoteHost host, RemoteHost.Tunnel tunnel, DockerGateway gateway) {
        this.host = host;
        this.tunnel = tunnel;
        this.gateway = gateway;
    }

    public RemoteHost getHost() {
        return host;
    }

    public DockerGateway getGateway() {
        return gateway;
    }

    public boolean isOpen() {
        return tunnel.isOpen();
    }

    /**
     * @param localGateway local docker gateway, used to create a gateway connected to the forwarded socket
     * @return the open connection to the docker daemon of {@param host} (opened if needed)
     */
    public static RemoteDocker connect(RemoteHost host, DockerGateway localGateway) throws IOException {
        synchronized (CONNECTIONS) {
            RemoteDocker c = CONNECTIONS.get(host.getName());
            if (c != null && c.isOpen() && c.host.getDestination().equals(host.getDestination())) return c;
            if (c != null) c.tunnel.close();
            CONNECTIONS.remove(host.getName());
            RemoteHost.Tunnel t = host.forwardSocket(RemoteHost.DOCKER_SOCKET, host.defaultDockerSocket());
            DockerGateway g = localGateway.connect("unix://" + t.local);
            if (!g.dockerStarted()) {
                t.close();
                throw new IOException("Docker is not reachable on " + host.getName() + " (is docker installed and is the user allowed to use it?)");
            }
            c = new RemoteDocker(host, t, g);
            CONNECTIONS.put(host.getName(), c);
            logger.debug("docker of {} connected through {}", host.getName(), t.local);
            return c;
        }
    }

    /**
     * @return the open connection to the docker daemon of the host named {@param hostName}, or null if not connected (no connection is attempted)
     */
    public static RemoteDocker getIfConnected(String hostName) {
        synchronized (CONNECTIONS) {
            RemoteDocker c = CONNECTIONS.get(hostName);
            return c != null && c.isOpen() ? c : null;
        }
    }

    /**
     * Closes all connections (running containers are not stopped)
     */
    public static void closeAll() {
        synchronized (CONNECTIONS) {
            CONNECTIONS.values().forEach(c -> c.tunnel.close());
            CONNECTIONS.clear();
        }
    }
}
