package org.kendar.llm.setup.draft;

import java.util.List;

public record DraftSummary(DraftMeta meta, List<String> sections) {
}
