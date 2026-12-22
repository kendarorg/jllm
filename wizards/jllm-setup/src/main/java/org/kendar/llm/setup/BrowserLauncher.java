package org.kendar.llm.setup;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;

/** Opens a URL or a folder with the operating system's own opener; AWT is not used (its toolkit thread can crash the JVM on display changes). */
public final class BrowserLauncher {

    private BrowserLauncher() {
    }

    public static boolean open(URI uri) {
        String url = uri.toString();
        return start(switch (os()) {
            case WINDOWS -> List.of("rundll32", "url.dll,FileProtocolHandler", url);
            case MAC -> List.of("open", url);
            case OTHER -> List.of("xdg-open", url);
        });
    }

    /** Shows the file in the file manager: selected in Explorer and Finder, its folder elsewhere. */
    public static boolean reveal(Path file) {
        Path abs = file.toAbsolutePath().normalize();
        return start(switch (os()) {
            case WINDOWS -> List.of("explorer", "/select," + abs);
            case MAC -> List.of("open", "-R", abs.toString());
            case OTHER -> List.of("xdg-open", abs.getParent().toString());
        });
    }

    private enum Os { WINDOWS, MAC, OTHER }

    private static Os os() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("win") ? Os.WINDOWS : os.contains("mac") ? Os.MAC : Os.OTHER;
    }

    private static boolean start(List<String> command) {
        try {
            new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
