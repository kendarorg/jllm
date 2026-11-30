package com.example.expenses.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

class PeriodTest {

    private static Period.Preset preset(String label) {
        return Period.presets().stream().filter(p -> p.getLabel().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError("missing preset " + label));
    }

    @Test
    void defaultsToJanFirstOfCurrentYearThroughToday() {
        Period p = new Period(null, null);
        LocalDate today = LocalDate.now();
        assertEquals(LocalDate.of(today.getYear(), 1, 1), p.getFrom());
        assertEquals(today, p.getTo());
    }

    @Test
    void keepsGivenBounds() {
        Period p = new Period(LocalDate.of(2024, 2, 1), LocalDate.of(2024, 2, 29));
        assertEquals(LocalDate.of(2024, 2, 1), p.getFrom());
        assertEquals(LocalDate.of(2024, 2, 29), p.getTo());
    }

    @Test
    void sameDayBoundsAreAllowed() {
        LocalDate d = LocalDate.of(2024, 5, 5);
        Period p = new Period(d, d);
        assertEquals(d, p.getFrom());
        assertEquals(d, p.getTo());
    }

    @Test
    void swapsReversedBounds() {
        Period p = new Period(LocalDate.of(2024, 5, 31), LocalDate.of(2024, 5, 1));
        assertEquals(LocalDate.of(2024, 5, 1), p.getFrom());
        assertEquals(LocalDate.of(2024, 5, 31), p.getTo());
    }

    @Test
    void onlyFromGivenDefaultsToToToday() {
        LocalDate from = LocalDate.now().minusDays(3);
        Period p = new Period(from, null);
        assertEquals(from, p.getFrom());
        assertEquals(LocalDate.now(), p.getTo());
    }

    @Test
    void onlyToGivenInThePastDefaultsFromToYearStartOrSwaps() {
        LocalDate today = LocalDate.now();
        LocalDate yearStart = today.withDayOfYear(1);
        // a "to" before this year's start makes the default "from" later than "to": bounds are swapped
        LocalDate to = yearStart.minusDays(10);
        Period p = new Period(null, to);
        assertEquals(to, p.getFrom());
        assertEquals(yearStart, p.getTo());
    }

    @Test
    void hasFivePresetsWithExpectedLabelsInOrder() {
        List<String> labels = Period.presets().stream().map(Period.Preset::getLabel).collect(Collectors.toList());
        assertEquals(Arrays.asList("This month", "Last month", "Last 3 months", "This year", "Last year"), labels);
    }

    @Test
    void thisMonthStartsOnDayOneAndEndsToday() {
        LocalDate today = LocalDate.now();
        Period.Preset p = preset("This month");
        assertEquals(today.withDayOfMonth(1), p.getFrom());
        assertEquals(1, p.getFrom().getDayOfMonth());
        assertEquals(today, p.getTo());
    }

    @Test
    void lastMonthEndsTheDayBeforeThisMonthStarts() {
        LocalDate monthStart = LocalDate.now().withDayOfMonth(1);
        Period.Preset p = preset("Last month");
        assertEquals(monthStart.minusMonths(1), p.getFrom());
        assertEquals(monthStart.minusDays(1), p.getTo());
        assertEquals(1, p.getFrom().getDayOfMonth());
    }

    @Test
    void lastThreeMonthsCoversCurrentAndTwoPreviousMonths() {
        LocalDate today = LocalDate.now();
        Period.Preset p = preset("Last 3 months");
        assertEquals(today.withDayOfMonth(1).minusMonths(2), p.getFrom());
        assertEquals(today, p.getTo());
    }

    @Test
    void thisYearAndLastYear() {
        LocalDate today = LocalDate.now();
        LocalDate yearStart = today.withDayOfYear(1);

        Period.Preset thisYear = preset("This year");
        assertEquals(yearStart, thisYear.getFrom());
        assertEquals(today, thisYear.getTo());

        Period.Preset lastYear = preset("Last year");
        assertEquals(LocalDate.of(today.getYear() - 1, 1, 1), lastYear.getFrom());
        assertEquals(LocalDate.of(today.getYear() - 1, 12, 31), lastYear.getTo());
    }

    @Test
    void everyPresetIsAValidOrderedRange() {
        for (Period.Preset p : Period.presets()) {
            assertTrue(!p.getFrom().isAfter(p.getTo()), p.getLabel());
        }
    }
}
