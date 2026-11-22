package bacmman.core.remote;

import java.util.ArrayList;
import java.util.List;

/**
 * Run on a remote host after an installation ({@link RemoteInstaller}): loads (and initializes) the given classes, e.g. the database module and the plugins of a dataset, and initializes bacmman.
 * Prints {@code OK} or one line {@code MISSING <class>: <error>} per class that could not be loaded; exit code 0 if all classes were loaded.
 */
public class RemoteCheck {
    public static void main(String[] classes) {
        List<String> errors = new ArrayList<>();
        try {
            bacmman.core.Core.getCore();
        } catch (Throwable t) {
            errors.add("bacmman.core.Core: " + t);
        }
        for (String c : classes) {
            try {
                Class.forName(c, true, RemoteCheck.class.getClassLoader());
            } catch (Throwable t) {
                errors.add(c + ": " + t);
            }
        }
        if (errors.isEmpty()) System.out.println("OK");
        else errors.forEach(e -> System.out.println("MISSING " + e));
        System.exit(errors.isEmpty() ? 0 : 1);
    }
}
