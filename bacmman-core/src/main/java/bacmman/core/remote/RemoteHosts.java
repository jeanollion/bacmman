package bacmman.core.remote;

import bacmman.ui.PropertyUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Configured remote hosts ({@link RemoteHost}), stored in the user properties of bacmman (shared by all datasets)
 */
public class RemoteHosts {
    static final Logger logger = LoggerFactory.getLogger(RemoteHosts.class);
    public static final String PROPERTY = "remote_hosts";

    public static List<RemoteHost> list() {
        String json = PropertyUtils.get(PROPERTY);
        if (json == null || json.trim().isEmpty()) return new ArrayList<>();
        try {
            List<RemoteHost> res = new ArrayList<>();
            for (Object o : (JSONArray) new JSONParser().parse(json)) res.add(RemoteHost.fromJSONEntry((JSONObject) o));
            return res;
        } catch (Exception e) {
            logger.error("Invalid remote host configuration", e);
            return new ArrayList<>();
        }
    }

    public static RemoteHost get(String name) {
        return list().stream().filter(h -> h.getName().equals(name)).findFirst().orElse(null);
    }

    /**
     * Adds or replaces (same name) a host configuration
     */
    public static void save(RemoteHost host) {
        List<RemoteHost> hosts = list();
        hosts.removeIf(h -> h.getName().equals(host.getName()));
        hosts.add(host);
        store(hosts);
    }

    public static boolean remove(String name) {
        List<RemoteHost> hosts = list();
        boolean removed = hosts.removeIf(h -> h.getName().equals(name));
        if (removed) store(hosts);
        return removed;
    }

    static void store(List<RemoteHost> hosts) {
        JSONArray a = new JSONArray();
        hosts.forEach(h -> a.add(h.toJSONEntry()));
        PropertyUtils.set(PROPERTY, a.toJSONString());
        PropertyUtils.saveParamChanges();
    }
}
