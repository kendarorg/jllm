package org.kendar.llm.harness.tools;

import java.util.List;

/** The Google server-side tools, registered with the standard tools (all switched off by default). */
public final class GoogleNativeTools implements HarnessToolSet {

    @Override
    public List<HarnessTool> tools() {
        return List.of(new GoogleNativeTool(GoogleNativeTool.Kind.SEARCH),
                new GoogleNativeTool(GoogleNativeTool.Kind.URL_CONTEXT),
                new GoogleNativeTool(GoogleNativeTool.Kind.CODE_EXECUTION));
    }
}
