package org.kendar.llm.harness.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PeerClassLoaderTest {

    /** Lives in "plugin A". */
    public static class Base {
        public static int shared;
    }

    /** Lives in "plugin B", extends the class of A. */
    public static class Extension extends Base {
    }

    private static Path jarOf(Path dir, String name, Class<?>... classes) throws IOException {
        Path jar = dir.resolve(name);
        try (OutputStream os = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(os)) {
            for (Class<?> c : classes) {
                String entry = c.getName().replace('.', '/') + ".class";
                out.putNextEntry(new JarEntry(entry));
                try (InputStream in = c.getClassLoader().getResourceAsStream(entry)) {
                    in.transferTo(out);
                }
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void aPluginSeesTheClassesOfAnotherPluginAsTheSameClasses(@TempDir Path dir) throws Exception {
        List<PeerClassLoader> peers = new ArrayList<>();
        ClassLoader parent = ClassLoader.getPlatformClassLoader();
        PeerClassLoader a = new PeerClassLoader(jarOf(dir, "a.jar", Base.class).toUri().toURL(), parent, peers);
        PeerClassLoader b = new PeerClassLoader(jarOf(dir, "b.jar", Extension.class).toUri().toURL(), parent, peers);
        peers.add(a);
        peers.add(b);
        try (a; b) { // closed so the temp dir can be deleted on Windows
            Class<?> base = a.loadClass(Base.class.getName());
            Class<?> ext = b.loadClass(Extension.class.getName());
        assertSame(a, base.getClassLoader());
        assertSame(b, ext.getClassLoader());
        assertSame(base, ext.getSuperclass(), "one Base, so one set of statics");
            assertSame(base, b.loadClass(Base.class.getName()));
        }
    }

    @Test
    void aClassNobodyHasIsStillNotFound(@TempDir Path dir) throws Exception {
        List<PeerClassLoader> peers = new ArrayList<>();
        PeerClassLoader a = new PeerClassLoader(jarOf(dir, "a.jar", Base.class).toUri().toURL(),
                ClassLoader.getPlatformClassLoader(), peers);
        peers.add(a);
        try (a) {
            assertThrows(ClassNotFoundException.class, () -> a.loadClass("no.such.Thing"));
        }
    }
}
