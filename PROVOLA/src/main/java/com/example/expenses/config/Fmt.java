package com.example.expenses.config;

import java.math.BigDecimal;
import java.util.Locale;

import org.springframework.stereotype.Component;

/** Template helper, used as ${@fmt.money(cents)}. */
@Component("fmt")
public class Fmt {

    public String money(long cents) {
        return String.format(Locale.US, "%,.2f", BigDecimal.valueOf(cents, 2));
    }

    /** Non-breaking-space indentation for tree levels inside select options. */
    public String indent(int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            sb.append("\u00A0\u00A0\u00A0");
        }
        return sb.toString();
    }

    /** Plain decimal for form inputs, e.g. 1250 -> "12.50". */
    public String plain(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }
}
