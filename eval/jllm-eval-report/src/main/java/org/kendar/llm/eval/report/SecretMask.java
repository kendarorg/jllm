package org.kendar.llm.eval.report;

/** Masks the secret values of the run in everything the reports write. */
public interface SecretMask {

    /** Writes the text as it is: for files already masked when the run wrote them. */
    SecretMask NONE = new SecretMask() {
        @Override
        public String mask(String text) {
            return text;
        }

        @Override
        public String maskJson(String json) {
            return json;
        }
    };

    String mask(String text);

    /** As {@link #mask}, keeping serialized JSON valid. */
    String maskJson(String json);
}
