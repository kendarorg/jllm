package org.kendar.llm.setup;

import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;

import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;

public final class SetupMain {

    private static final String NO_BROWSER = "--no-browser";
    private static final String DRAFT_DIR = "--draft-dir";

    private SetupMain() {
    }

    public static void main(String[] args) throws Exception {
        boolean openBrowser = Arrays.stream(args).noneMatch(NO_BROWSER::equals);
        Path home = Path.of(System.getProperty("user.home"));
        Path draftDir = draftDir(args, home);
        DraftService drafts = new DraftService(new DraftStore(draftDir), Path.of("").toAbsolutePath(), home, Clock.systemUTC());
        String token = newToken();
        try (SetupServer server = new SetupServer(token, 0, new SetupApi(drafts))) {
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/#token=" + token);
            System.out.println("jllm setup running at " + uri);
            System.out.println("Draft folder: " + draftDir);
            System.out.println("Press Ctrl+C to stop.");
            if (openBrowser && !BrowserLauncher.open(uri)) {
                System.out.println("Could not open a browser. Open the address above manually.");
            }
            CountDownLatch stop = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(stop::countDown));
            stop.await();
        }
    }

    private static Path draftDir(String[] args, Path home) {
        for (int i = 0; i < args.length - 1; i++) {
            if (DRAFT_DIR.equals(args[i])) {
                return Path.of(args[i + 1]).toAbsolutePath().normalize();
            }
        }
        return home.resolve(".jllm-setup");
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
