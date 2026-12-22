package org.kendar.llm.setup;

import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;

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
    private static final SecureRandom RANDOM = new SecureRandom();

    private SetupMain() {
    }

    public static void main(String[] args) throws Exception {
        boolean openBrowser = Arrays.stream(args).noneMatch(NO_BROWSER::equals);
        Path home = Path.of(System.getProperty("user.home"));
        Path defaultDraftDir = home.resolve(".jllm-setup");
        // setup.json next to the setup jar (the release folder); in the default draft folder when that is not writable
        SetupFile setup = SetupFile.beside(runningJar(), defaultDraftDir);
        Path draftDir = draftDir(args, setup, defaultDraftDir);
        DraftStore store = new DraftStore(draftDir);
        store.createRoot();
        setup.writeDraftDir(draftDir);
        DraftService drafts = new DraftService(store, setup, Path.of("").toAbsolutePath(), home, Clock.systemUTC());
        String token = newToken();
        try (SetupServer server = new SetupServer(token, 0, new SetupApi(drafts))) {
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/#token=" + token);
            System.out.println("jllm setup running at " + uri);
            System.out.println("Draft folder: " + draftDir);
            System.out.println("Setup file: " + setup.file());
            System.out.println("Press Ctrl+C to stop.");
            if (openBrowser && !BrowserLauncher.open(uri)) {
                System.out.println("Could not open a browser. Open the address above manually.");
            }
            CountDownLatch stop = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(stop::countDown));
            stop.await();
        }
    }

    /** {@code --draft-dir}, else the draft folder of the last run (setup.json), else {@code ~/.jllm-setup}. */
    private static Path draftDir(String[] args, SetupFile setup, Path defaultDraftDir) {
        for (int i = 0; i < args.length - 1; i++) {
            if (DRAFT_DIR.equals(args[i])) {
                return Path.of(args[i + 1]).toAbsolutePath().normalize();
            }
        }
        return setup.draftDir().map(Path::of).orElse(defaultDraftDir);
    }

    /** The jar this class was loaded from; null when it runs from a classes folder or the location is unknown. */
    private static Path runningJar() {
        try {
            var source = SetupMain.class.getProtectionDomain().getCodeSource();
            return source == null ? null : Path.of(source.getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
