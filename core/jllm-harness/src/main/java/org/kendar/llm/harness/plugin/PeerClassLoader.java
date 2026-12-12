package org.kendar.llm.harness.plugin;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * Class loader of one plugin jar. A class it cannot find is looked up in the jars of the other plugins, so a plugin
 * that depends on another one ({@code provided}) sees the same classes, and so the same static state, as the plugin it
 * extends. The host's classes still come first (parent), then the plugin's own, then the peers'.
 */
final class PeerClassLoader extends URLClassLoader {

    static {
        ClassLoader.registerAsParallelCapable();
    }

    private final List<PeerClassLoader> peers;

    /** @param peers the loaders of all the plugin jars, filled by the caller; shared and read-only afterwards */
    PeerClassLoader(URL jar, ClassLoader parent, List<PeerClassLoader> peers) {
        super(new URL[]{jar}, parent);
        this.peers = peers;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        try {
            return super.findClass(name);
        } catch (ClassNotFoundException own) {
            for (PeerClassLoader peer : peers) {
                if (peer == this) continue;
                try {
                    return peer.loadOwn(name);
                } catch (ClassNotFoundException ignored) {
                    // not in that peer either
                }
            }
            throw own;
        }
    }

    /**
     * A class of this jar only, defined once. Takes no lock of this loader: the caller holds its own loader's lock for
     * the name, and two loaders looking into each other under their locks would deadlock. A concurrent definition of
     * the same class here is detected and the class already defined is returned.
     */
    private Class<?> loadOwn(String name) throws ClassNotFoundException {
        Class<?> c = findLoadedClass(name);
        if (c != null) return c;
        try {
            return super.findClass(name);
        } catch (LinkageError e) { // defined meanwhile by another thread: the same class
            Class<?> defined = findLoadedClass(name);
            if (defined != null) return defined;
            throw e;
        }
    }
}
