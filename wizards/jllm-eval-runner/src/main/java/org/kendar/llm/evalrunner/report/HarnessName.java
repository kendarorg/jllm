package org.kendar.llm.evalrunner.report;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Records and index rows written without a harness value carry it in the model name ({@code model [opencode]}). */
public final class HarnessName {
    private static final Pattern TAG = Pattern.compile("\\s*\\[([^\\[\\]]+)]\\s*$");

    private HarnessName() {
    }

    /** The bracketed name at the end of the model, else jllm. */
    public static String of(String model) {
        Matcher m = TAG.matcher(model);
        return m.find() ? m.group(1) : "jllm";
    }

    /** The model without a bracketed harness name. */
    public static String model(String model) {
        return TAG.matcher(model).replaceFirst("");
    }
}
