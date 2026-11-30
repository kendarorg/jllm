package org.kendar.llm.harness.llm;

/** A {@link ModelClient} whose credentials source and streaming can be set after construction. */
public interface ConfigurableModelClient extends ModelClient {

    /** Headers come from the source (per-user keys, OAuth) instead of the static key. */
    ConfigurableModelClient authSource(AuthSource source);

    /** false: {@link #stream} makes a plain call. Default true. */
    ConfigurableModelClient streaming(boolean on);
}
