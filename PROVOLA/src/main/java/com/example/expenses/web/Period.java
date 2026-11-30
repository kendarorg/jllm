package com.example.expenses.web;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** A date range chosen on a page (inclusive), with quick-select presets. */
public class Period {

    public static class Preset {
        private final String label;
        private final LocalDate from;
        private final LocalDate to;

        Preset(String label, LocalDate from, LocalDate to) {
            this.label = label;
            this.from = from;
            this.to = to;
        }

        public String getLabel() {
            return label;
        }

        public LocalDate getFrom() {
            return from;
        }

        public LocalDate getTo() {
            return to;
        }
    }

    private final LocalDate from;
    private final LocalDate to;

    /** Defaults to the current year; swaps the bounds if they are reversed. */
    public Period(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now();
        LocalDate f = from != null ? from : today.withDayOfYear(1);
        LocalDate t = to != null ? to : today;
        if (f.isAfter(t)) {
            LocalDate tmp = f;
            f = t;
            t = tmp;
        }
        this.from = f;
        this.to = t;
    }

    public LocalDate getFrom() {
        return from;
    }

    public LocalDate getTo() {
        return to;
    }

    public static List<Preset> presets() {
        LocalDate today = LocalDate.now();
        LocalDate monthStart = today.withDayOfMonth(1);
        LocalDate lastMonthStart = monthStart.minusMonths(1);
        LocalDate yearStart = today.withDayOfYear(1);
        List<Preset> list = new ArrayList<>();
        list.add(new Preset("This month", monthStart, today));
        list.add(new Preset("Last month", lastMonthStart, monthStart.minusDays(1)));
        list.add(new Preset("Last 3 months", monthStart.minusMonths(2), today));
        list.add(new Preset("This year", yearStart, today));
        list.add(new Preset("Last year", yearStart.minusYears(1), yearStart.minusDays(1)));
        return list;
    }
}
