package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotAccount.DayCheck;
import com.tradevision.model.StockBotAccount.RunCheck;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Keeps one trading day's run notes, so the screen can still say in the afternoon why nothing was
 * bought in the morning. A note that comes back on later runs, with other numbers or other stocks,
 * stays one line: its first and last time, how many runs said it, and its newest wording.
 */
final class RunDayLog {

    /** More kinds of note than a day has; a guard on the size of the account's document. */
    static final int MAX_LINES = 60;

    /** The stocks listed after a reason: "…(VWAP filter): TCS ₹2,510, ITC ₹301." */
    private static final Pattern NAMES = Pattern.compile("(\\)|confidence|per trade): .*$");
    private static final Pattern COUNTED = Pattern.compile("\\d+ (stock|buy call|breakout)s?\\b");
    private static final Pattern NUMBER = Pattern.compile("\\d[\\d,.]*");

    private RunDayLog() {}

    static void add(StockBotAccount a, List<RunCheck> checks, LocalDate day, Instant at) {
        boolean sameDay = day.toString().equals(a.getDayLogDate()) && a.getDayLog() != null;
        List<DayCheck> log = sameDay ? new ArrayList<>(a.getDayLog()) : new ArrayList<>();
        for (RunCheck c : checks) {
            if (c.getText().contains("Waiting for the next Nifty 100 scan")) continue;   // every run between two scans
            String kind = kind(c);
            DayCheck same = log.stream().filter(d -> kind.equals(kind(d))).findFirst().orElse(null);
            if (same == null) {
                if (log.size() < MAX_LINES) log.add(new DayCheck(c.getLevel(), c.getText(), at, at, 1));
            } else if (!at.equals(same.getLastAt())) {
                same.setText(c.getText());
                same.setLastAt(at);
                same.setRuns(same.getRuns() + 1);
            }
        }
        a.setDayLogDate(day.toString());
        a.setDayLog(log);
    }

    private static String kind(RunCheck c) { return kind(c.getLevel(), c.getText()); }
    private static String kind(DayCheck d) { return kind(d.getLevel(), d.getText()); }

    static String kind(String level, String text) {
        String t = NAMES.matcher(text).replaceFirst("$1");
        t = COUNTED.matcher(t).replaceAll("# $1");
        return level + ' ' + NUMBER.matcher(t).replaceAll("#");
    }
}
