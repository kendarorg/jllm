package org.kendar.llm.docs;

import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;

/** Lets {@code read_file} read docx files. */
public final class DocsPlugin implements HarnessPlugin {

    @Override
    public String id() {
        return "docs";
    }

    @Override
    public PluginDescriptor describe() {
        return PluginDescriptor.of("Lets read_file read Word documents (docx).");
    }

    @Override
    public void install(PluginRegistrar registrar) {
        registrar.documentReader(new DocxReader());
    }
}
