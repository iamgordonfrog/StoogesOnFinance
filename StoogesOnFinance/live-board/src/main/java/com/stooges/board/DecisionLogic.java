package com.stooges.board;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure (no Spring, no I/O) logic for the 2x Decision Desk: risk math, vote aggregation across samples,
 * and deterministic validators. Kept separate so it can be unit-tested with plain javac.
 */
public final class DecisionLogic {

    private DecisionLogic() {}

    // ---------------------------------------------------------------- risk math

    /** Abramowitz & Stegun 26.2.17 standard normal CDF (same approximation the board already used). */
    public static double normalCdf(double z) {
        double t = 1.0 / (1.0 + 0.2316419 * Math.abs(z));
        double d = 0.3989423 * Math.exp(-z * z / 2.0);
        double p = d * t * (0.3193815 + t * (-0.3565638 + t * (1.781478 + t * (-1.821256 + t * 1.330274))));
        return z > 0 ? 1.0 - p : p;
    }

    /** Distance to a barrier (fraction of spot) in 1-day sigmas. 99 when vol is unusable. */
    public static double sigmaAway(double distFrac, double annualVol, double days, double daysPerYear) {
        double sigma = annualVol * Math.sqrt(days / daysPerYear);
        return sigma > 0 ? distFrac / sigma : 99.0;
    }

    /** Probability (in percent, one decimal, capped 99.9) that price touches a barrier distFrac away within `days`. */
    public static double touchPct(double distFrac, double annualVol, double days, double daysPerYear) {
        double z = sigmaAway(distFrac, annualVol, days, daysPerYear);
        return Math.min(99.9, Math.round(2.0 * normalCdf(-z) * 1000.0) / 10.0);
    }

    /** Daily-reset volatility drag in percent: 0.5 * L * (L-1) * sigma^2 * T. */
    public static double decayPct(double leverageAbs, double annualVol, double days, double daysPerYear) {
        return 0.5 * leverageAbs * Math.max(0.0, leverageAbs - 1.0) * annualVol * annualVol * (days / daysPerYear) * 100.0;
    }

    /** Symmetric noise ladder text. Contains NO directional information on purpose. */
    public static String noiseLadder(double annualVol, double days, double daysPerYear, double... levelsPct) {
        StringBuilder sb = new StringBuilder();
        sb.append("Probability that the underlying TOUCHES a level this far from spot at any time within the window (zero drift, model vol): ");
        for (int i = 0; i < levelsPct.length; i++) {
            if (i > 0) sb.append(", ");
            double tp = touchPct(levelsPct[i] / 100.0, annualVol, days, daysPerYear);
            sb.append("+/-").append(fmt(levelsPct[i], 0)).append("%: ").append(fmt(tp, 1)).append("%");
        }
        sb.append(". SYMMETRIC noise measure: a high number means high volatility, NOT a LONG or SHORT signal.");
        return sb.toString();
    }

    /** One-line price-action fact from daily closes (oldest first). */
    public static String priceAction(List<Double> closes, double daysPerYear) {
        if (closes == null || closes.size() < 21) return "UNAVAILABLE (not enough daily history)";
        int n = closes.size();
        double last = closes.get(n - 1);
        double c1 = closes.get(n - 2);
        double c5 = closes.get(n - 6);
        double c20 = closes.get(n - 21);
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY, sum = 0.0;
        for (int i = n - 20; i < n; i++) {
            double c = closes.get(i);
            hi = Math.max(hi, c);
            lo = Math.min(lo, c);
            sum += c;
        }
        double mean20 = sum / 20.0;
        double[] rets = new double[20];
        double rm = 0.0;
        for (int i = 0; i < 20; i++) {
            rets[i] = Math.log(closes.get(n - 20 + i) / closes.get(n - 21 + i));
            rm += rets[i];
        }
        rm /= 20.0;
        double var = 0.0;
        for (double r : rets) var += (r - rm) * (r - rm);
        var /= 19.0;
        double realized = Math.sqrt(var) * Math.sqrt(daysPerYear) * 100.0;
        return "Daily closes (latest price $" + fmt(last, 2) + "): 1d " + signed(pct(last, c1)) + "% | 5d " + signed(pct(last, c5))
            + "% | 20d " + signed(pct(last, c20)) + "% | 20d range $" + fmt(lo, 2) + "-$" + fmt(hi, 2)
            + " | latest close vs 20d mean " + signed(pct(last, mean20)) + "% | 20d realized vol " + fmt(realized, 1) + "% annualized";
    }

    public static double realizedVolPct(List<Double> closes, double daysPerYear) {
        if (closes == null || closes.size() < 21) return Double.NaN;
        int n = closes.size();
        double[] rets = new double[20];
        double rm = 0.0;
        for (int i = 0; i < 20; i++) {
            rets[i] = Math.log(closes.get(n - 20 + i) / closes.get(n - 21 + i));
            rm += rets[i];
        }
        rm /= 20.0;
        double var = 0.0;
        for (double r : rets) var += (r - rm) * (r - rm);
        var /= 19.0;
        return Math.sqrt(var) * Math.sqrt(daysPerYear) * 100.0;
    }

    // ---------------------------------------------------------------- moving averages and risk vol

    /** Simple moving average of the last n closes, or NaN when there is not enough history. */
    public static double sma(List<Double> closes, int n) {
        if (closes == null || closes.size() < n) return Double.NaN;
        double sum = 0.0;
        for (int i = closes.size() - n; i < closes.size(); i++) sum += closes.get(i);
        return sum / n;
    }

    /** Code-computed trend facts so every agent quotes the same moving averages. */
    /** Descriptive trend read from daily closes. Not an edge claim: it only counts which trend signals point which way. */
    public static String tapeRead(List<Double> closes) {
        if (closes == null || closes.size() < 201) return "Tape read: UNAVAILABLE (not enough daily closes).";
        double last = closes.get(closes.size() - 1);
        double s50 = sma(closes, 50), s200 = sma(closes, 200);
        double r5 = last / closes.get(closes.size() - 6) - 1.0, r20 = last / closes.get(closes.size() - 21) - 1.0;
        List<String> up = new ArrayList<>(), down = new ArrayList<>();
        (last >= s50 ? up : down).add(last >= s50 ? "above 50d" : "below 50d");
        (last >= s200 ? up : down).add(last >= s200 ? "above 200d" : "below 200d");
        (s50 >= s200 ? up : down).add(s50 >= s200 ? "50d above 200d" : "death cross (50d below 200d)");
        if (r5 > 0.01) up.add("5d " + fmt(r5 * 100, 1) + "%"); else if (r5 < -0.01) down.add("5d " + fmt(r5 * 100, 1) + "%");
        if (r20 > 0.03) up.add("20d +" + fmt(r20 * 100, 1) + "%"); else if (r20 < -0.03) down.add("20d " + fmt(r20 * 100, 1) + "%");
        int total = up.size() + down.size();
        String lean = up.size() == down.size() ? "MIXED" : (up.size() > down.size() ? "UP" : "DOWN");
        return "Tape read (code, descriptive only): " + lean + " trend, " + up.size() + " of " + total + " signals up"
            + (up.isEmpty() ? "" : " [" + String.join(", ", up) + "]") + ", " + down.size() + " down"
            + (down.isEmpty() ? "" : " [" + String.join(", ", down) + "]")
            + ". A trend lean is context, not an edge for a 2-day hold.";
    }

    public static String maSummary(List<Double> closes) {
        if (closes == null || closes.isEmpty()) return "UNAVAILABLE (no daily history)";
        double last = closes.get(closes.size() - 1);
        double s50 = sma(closes, 50);
        double s200 = sma(closes, 200);
        StringBuilder sb = new StringBuilder("Moving averages computed from daily closes by code: ");
        sb.append(Double.isNaN(s50) ? "50d SMA UNAVAILABLE (under 50 closes)"
            : "50d SMA $" + fmt(s50, 2) + " (price " + signed(pct(last, s50)) + "% vs it)");
        sb.append(" | ");
        sb.append(Double.isNaN(s200) ? "200d SMA UNAVAILABLE (under 200 closes)"
            : "200d SMA $" + fmt(s200, 2) + " (price " + signed(pct(last, s200)) + "% vs it)");
        if (!Double.isNaN(s50) && !Double.isNaN(s200)) {
            sb.append(" | 50d SMA is ").append(s50 < s200 ? "BELOW" : "ABOVE").append(" the 200d SMA");
        }
        return sb.toString();
    }

    /** Volatility used for risk odds: the highest of assumed, 20d realized and market-implied (any NaN is ignored). */
    public static double riskVol(double assumedFrac, double realizedPct, double dvolPct) {
        double v = assumedFrac;
        if (!Double.isNaN(realizedPct) && realizedPct / 100.0 > v) v = realizedPct / 100.0;
        if (!Double.isNaN(dvolPct) && dvolPct / 100.0 > v) v = dvolPct / 100.0;
        return v;
    }

    /** Which input set the risk vol, for display. */
    public static String riskVolSource(double assumedFrac, double realizedPct, double dvolPct) {
        double v = riskVol(assumedFrac, realizedPct, dvolPct);
        if (!Double.isNaN(realizedPct) && Math.abs(v - realizedPct / 100.0) < 1e-9) return "20d realized";
        if (!Double.isNaN(dvolPct) && Math.abs(v - dvolPct / 100.0) < 1e-9) return "Deribit DVOL";
        return "assumed";
    }

    private static double pct(double a, double b) {
        return b == 0.0 ? 0.0 : (a / b - 1.0) * 100.0;
    }

    private static String signed(double v) {
        return (v >= 0 ? "+" : "") + fmt(v, 1);
    }

    public static String fmt(double v, int dp) {
        return String.format(Locale.ROOT, "%." + dp + "f", v);
    }

    // ---------------------------------------------------------------- vote aggregation

    /** One complete debate: final stances after Round 2. Macro + Fundamentals vote; Quant is the red team. */
    public record Sample(String macroStance, int macroConf, String fundStance, int fundConf,
                         String quantStance, int quantConf, int quantCounterStrength) {}

    public record Result(String verdict, String majorityLabel, String sizeHint, double meanConf,
                         Map<String, Integer> sampleVerdicts, int validSamples,
                         int representativeIndex, boolean redTeamBites) {}

    /** Outcome of one sample: LONG / SHORT when both voters agree on a direction, otherwise NONE. */
    public static String sampleOutcome(Sample s) {
        if (s.macroStance().equals(s.fundStance())
            && ("LONG".equals(s.macroStance()) || "SHORT".equals(s.macroStance()))) {
            return s.macroStance();
        }
        return "NONE";
    }

    public static double voterMean(Sample s) {
        return (s.macroConf() + s.fundConf()) / 2.0;
    }

    public static boolean redTeamBites(Sample s, String verdict) {
        return !s.quantStance().equals(verdict) || s.quantCounterStrength() >= 70;
    }

    /**
     * @param valid             valid samples only
     * @param requestedSamples  how many were asked for
     */
    public static Result aggregate(List<Sample> valid, int requestedSamples, double minMeanConf, double minAgreeFraction) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("LONG", 0);
        counts.put("SHORT", 0);
        counts.put("NO_TRADE", 0);
        counts.put("INVALID", Math.max(0, requestedSamples - valid.size()));
        int n = valid.size();
        int minValid = Math.max(1, (int) Math.ceil(requestedSamples / 2.0));
        if (n == 0 || n < minValid) {
            return new Result("NO_TRADE", "INSUFFICIENT VALID SAMPLES (" + n + "/" + requestedSamples + ")", "N/A",
                0.0, counts, n, 0, false);
        }
        int longs = 0, shorts = 0;
        for (Sample s : valid) {
            switch (sampleOutcome(s)) {
                case "LONG" -> { longs++; counts.merge("LONG", 1, Integer::sum); }
                case "SHORT" -> { shorts++; counts.merge("SHORT", 1, Integer::sum); }
                default -> counts.merge("NO_TRADE", 1, Integer::sum);
            }
        }
        String winner = longs > shorts ? "LONG" : shorts > longs ? "SHORT" : null;
        int winCount = "LONG".equals(winner) ? longs : "SHORT".equals(winner) ? shorts : 0;
        int need = (int) Math.ceil(minAgreeFraction * n - 1e-9);

        double sum = 0.0;
        int firstWin = -1;
        List<Sample> winners = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (winner != null && winner.equals(sampleOutcome(valid.get(i)))) {
                sum += voterMean(valid.get(i));
                winners.add(valid.get(i));
                if (firstWin < 0) firstWin = i;
            }
        }
        double meanConf = winners.isEmpty() ? 0.0 : sum / winners.size();
        String where = n == 1 ? "" : " in " + winCount + "/" + n + " samples";

        if (winner == null || winCount < need) {
            String label = n == 1
                ? "NO MAJORITY (voters disagree)"
                : "NO MAJORITY (LONG " + longs + " | SHORT " + shorts + " | split " + counts.get("NO_TRADE") + " of " + n + " samples)";
            return new Result("NO_TRADE", label, "N/A", meanConf, counts, n, 0, false);
        }
        String label = "Voters agree " + winner + where + " (mean " + fmt(meanConf, 2) + ")";
        if (meanConf < minMeanConf) {
            return new Result("NO_TRADE", label + " - below " + fmt(minMeanConf, 0) + " bar", "N/A", meanConf, counts, n, firstWin, false);
        }
        int bites = 0;
        for (Sample s : winners) if (redTeamBites(s, winner)) bites++;
        boolean redBites = bites * 2 >= winners.size();
        return new Result(winner, label, redBites ? "HALF" : "FULL", meanConf, counts, n, firstWin, redBites);
    }

    // ---------------------------------------------------------------- validators

    private static final Pattern MONEY_OR_PCT = Pattern.compile(
        "\\$\\s?([0-9][0-9,]*(?:\\.[0-9]+)?)(\\s?(?:million|billion|thousand|[MBKmbk])(?![A-Za-z]))?|([0-9][0-9,]*(?:\\.[0-9]+)?)\\s?%");
    private static final Pattern ANY_NUMBER = Pattern.compile("[0-9][0-9,]*(?:\\.[0-9]+)?");

    private static double parseNum(String s) {
        return Double.parseDouble(s.replace(",", ""));
    }

    /** $ amounts and percentages quoted in `text` that appear nowhere in the fact sheet text. Max 3 returned. */
    public static List<String> unsourcedNumbers(String text, String factSheetText) {
        return unsourcedNumbers(text, factSheetText, Double.NaN);
    }

    /** Same, but dollar levels that are plain arithmetic on spot (spot +/- 1, 2, 3, 4, 5, 7, 10, 15, 20 percent) count as sourced. */
    public static List<String> unsourcedNumbers(String text, String factSheetText, double spot) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        List<Double> allowed = new ArrayList<>();
        Matcher am = ANY_NUMBER.matcher(factSheetText == null ? "" : factSheetText);
        while (am.find()) {
            try { allowed.add(parseNum(am.group())); } catch (NumberFormatException ignored) {}
        }
        if (!Double.isNaN(spot) && spot > 0) {
            for (double pc : new double[]{1, 2, 3, 4, 5, 7, 10, 15, 20}) {
                allowed.add(spot * (1.0 + pc / 100.0));
                allowed.add(spot * (1.0 - pc / 100.0));
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        Matcher m = MONEY_OR_PCT.matcher(text);
        while (m.find() && out.size() < 3) {
            String raw = m.group(1) != null ? m.group(1) : m.group(3);
            String suffix = m.group(1) != null && m.group(2) != null ? m.group(2).trim() : "";
            String shown = m.group(1) != null ? "$" + raw + suffix : raw + "%";
            double v;
            try { v = parseNum(raw); } catch (NumberFormatException e) { continue; }
            if (!suffix.isEmpty()) {
                String s = suffix.toLowerCase(Locale.ROOT);
                if (s.startsWith("b")) v *= 1e9;
                else if (s.startsWith("k") || s.startsWith("t")) v *= 1e3;
                else v *= 1e6;
            }
            boolean ok = false;
            for (double a : allowed) {
                if (Math.abs(a - v) <= Math.max(0.011, 0.005 * Math.abs(v))) { ok = true; break; }
            }
            if (!ok && seen.add(shown)) out.add(shown);
        }
        return out;
    }

    private static final Pattern TOUCH_WORD = Pattern.compile("touch|stop[- ]?(?:out|hit|distance|level)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIRECTION_WORD = Pattern.compile(
        "favou?rs?|supports?|skews?|edge|tailwind|bullish|bearish|downside continuation|upside continuation|asymmetr", Pattern.CASE_INSENSITIVE);

    private static final Pattern NEGATED = Pattern.compile(
        "symmetric|non-?directional|not (?:a )?(?:directional|signal|evidence)|no (?:directional|statistical|clear)? ?(?:edge|signal|evidence)|never (?:an? )?(?:edge|signal)|not (?:an )?edge",
        Pattern.CASE_INSENSITIVE);

    /** True when a sentence cites touch/stop odds AND uses them as directional evidence. */
    public static boolean touchUsedAsDirection(String text) {
        if (text == null) return false;
        for (String sentence : text.split("(?<=[.;!?])\\s+")) {
            if (NEGATED.matcher(sentence).find()) continue;   // "symmetric ... not directional evidence" is the correct usage
            if (TOUCH_WORD.matcher(sentence).find() && DIRECTION_WORD.matcher(sentence).find()) return true;
        }
        return false;
    }

    private static final Pattern INVALIDATION = Pattern.compile(
        "invalidat\\w*[^$]{0,200}?\\b(above|over|exceed\\w*|reclaim\\w*|surpass\\w*|below|under|loses?)\\b[^$0-9]{0,30}\\$\\s?([0-9][0-9,]*(?:\\.[0-9]+)?)",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern UNIT_AFTER = Pattern.compile("^\\s?(?:m|mm|b|bn|k|x|bps|%|million|billion|thousand)(?![a-z])");
    private static final Pattern NON_PRICE_METRIC = Pattern.compile(
        "\\b(?:open interest|oi|funding|volume|yield|eps|margins?|rates?|multiple|p/e|ratio|dvol|volatility|flows?|sentiment|revenue|market share|market cap|fear)\\b");

    /** Flags forecasts that already sit beyond the agent's own stated invalidation level. */
    public static List<String> invalidationConflicts(String agent, String rationale, Map<String, BigDecimal> forecasts) {
        List<String> flags = new ArrayList<>();
        if (rationale == null || forecasts == null) return flags;
        Matcher m = INVALIDATION.matcher(rationale);
        if (!m.find()) return flags;
        String word = m.group(1).toLowerCase(Locale.ROOT);
        double level;
        try { level = parseNum(m.group(2)); } catch (NumberFormatException e) { return flags; }
        // Not a price level: unit suffix right after the number ($250M, 3%, 2x) ...
        int numEnd = m.end(2);
        String after = rationale.substring(numEnd, Math.min(rationale.length(), numEnd + 12)).toLowerCase(Locale.ROOT);
        if (UNIT_AFTER.matcher(after).find()) return flags;
        // ... or a non-price metric named between the word "invalidation" and the number (open interest, funding, EPS, margin ...)
        String between = rationale.substring(m.start(), m.start(2)).toLowerCase(Locale.ROOT);
        if (NON_PRICE_METRIC.matcher(between).find()) return flags;
        // ... or a level wildly out of scale with the forecasts it is supposed to bound
        List<Double> positives = new ArrayList<>();
        for (BigDecimal b : forecasts.values()) if (b != null && b.doubleValue() > 0) positives.add(b.doubleValue());
        if (!positives.isEmpty()) {
            java.util.Collections.sort(positives);
            double median = positives.get(positives.size() / 2);
            if (level < 0.25 * median || level > 4.0 * median) return flags;
        }
        boolean upside = word.equals("above") || word.equals("over") || word.startsWith("exceed")
            || word.startsWith("reclaim") || word.startsWith("surpass");
        for (Map.Entry<String, BigDecimal> e : forecasts.entrySet()) {
            double v = e.getValue().doubleValue();
            if (upside && v > level) {
                flags.add(agent + ": " + e.getKey() + " forecast $" + fmt(v, 2) + " is already above its own invalidation level $" + fmt(level, 2));
            } else if (!upside && v < level) {
                flags.add(agent + ": " + e.getKey() + " forecast $" + fmt(v, 2) + " is already below its own invalidation level $" + fmt(level, 2));
            }
        }
        return flags;
    }
}