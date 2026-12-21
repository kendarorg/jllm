package org.kendar.llm.setup;

import java.io.IOException;
import java.net.URI;
import java.util.List;

/** Opens a URL with the operating system's own opener; AWT is not used (its toolkit thread can crash the JVM on display changes). */
public final class BrowserLauncher {

    private BrowserLauncher() {
    }

    public static boolean open(URI uri) {
        String os = System.getProperty("os.name", "").toLowerCase();
        String url = uri.toString();
        List<String> command;
        if (os.contains("win")) {
            command = List.of("rundll32", "url.dll,FileProtocolHandler", url);
        } else if (os.contains("mac")) {
            command = List.of("open", url);
        } else {
            command = List.of("xdg-open", url);
        }
        try {
            new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
