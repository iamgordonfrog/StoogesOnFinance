package com.stooges.board;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/board")
public class LiveBoardController {

    private static final Path BUDGET_FILE = Path.of("api-budget.json");
    private static final Path HISTORY_FILE = Path.of("history.json");
    // Gemini Flash-Lite approximate per-1M token pricing (USD)
    /** Gemini 3.5 Flash Lite list prices per 1M tokens. Override in application.yml (stooges.budget.*) if Google changes them. */
    @org.springframework.beans.factory.annotation.Value("${stooges.budget.input-rate-per-1m:0.30}")
    private BigDecimal inputRatePer1M = new BigDecimal("0.30");
    @org.springframework.beans.factory.annotation.Value("${stooges.budget.output-rate-per-1m:2.50}")
    private BigDecimal outputRatePer1M = new BigDecimal("2.50");
    private static final BigDecimal ONE_MILLION = new BigDecimal("1000000");

    // Quote cache TTLs (ms)
    private static final long CRYPTO_TTL_MS = 20_000L;
    private static final long EQUITY_TTL_MS = 30_000L;

    private final BoardProperties props;
    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<String, CachedQuote> quoteCache = new ConcurrentHashMap<>();

    private final AtomicInteger runCount = new AtomicInteger(0);
    private final AtomicLong totalTokens = new AtomicLong(0);
    private final AtomicReference<BigDecimal> spentUsd = new AtomicReference<>(BigDecimal.ZERO);

    private static final Map<String, BigDecimal> SAMPLE_QUOTES = Map.ofEntries(
        Map.entry("MU", new BigDecimal("765.01")),
        Map.entry("NVDA", new BigDecimal("139.65")),
        Map.entry("AVGO", new BigDecimal("394.72")),
        Map.entry("AMD", new BigDecimal("476.67")),
        Map.entry("MRVL", new BigDecimal("160.20")),
        Map.entry("NBIS", new BigDecimal("93.06")),
        Map.entry("GOOG", new BigDecimal("283.66")),
        Map.entry("HOOD", new BigDecimal("75.60")),
        Map.entry("GRAB", new BigDecimal("2.72")),
        Map.entry("ROK", new BigDecimal("398.34")),
        Map.entry("MSFT", new BigDecimal("456.26")),
        Map.entry("ARM", new BigDecimal("187.13")),
        Map.entry("ETH-USD", new BigDecimal("1498.27")),
        Map.entry("BTC-USD", new BigDecimal("46641.26")),
        Map.entry("OKLO", new BigDecimal("20.05")),
        Map.entry("BE", new BigDecimal("208.08"))
    );

    // Held shares for live P&L tracking on the 2x Risk Desk
    private static final Map<String, BigDecimal> HELD_SHARES = Map.of(
        "MUU",  new BigDecimal("1744.226"),
        "NVDU", new BigDecimal("166.651"),
        "ETHD", new BigDecimal("84")
    );

    // Per-asset annualized IV assumptions used for 2x ETF volatility decay & 1-sigma ranges
    private static final Map<String, Double> ANNUAL_VOL_BY_ASSET = Map.of(
        "ETH-USD", 0.70,
        "BTC-USD", 0.45,
        "MU",      0.53,
        "NVDA",    0.50
    );

    // Optional average cost basis for held positions (update with your actual broker fills)
    private static final Map<String, BigDecimal> HELD_AVG_COST = Map.of(
        "MUU",  new BigDecimal("13.39"),
        "NVDU", new BigDecimal("46.27"),
        "ETHD", new BigDecimal("50.32")
    );

    // Authoritative EPS fact sheet injected into council prompts so agents do not drift on units
    private static final Map<String, String> FACT_SHEETS = Map.of(
        "MU",      "MU Fact Sheet (as of Dec 2026): Trailing 4Q non-GAAP EPS ~$110.66 | FY27 Consensus EPS $175.05 (forward P/E = the anchor price divided by this EPS; compute it from the anchor, do not reuse an old multiple) | FY28 Consensus EPS $203.77 | FY29 Consensus EPS $194.68 | Non-GAAP GM ~87.0% (GAAP ~86.7%). Use ANNUALIZED FY27/FY28/FY29 EPS for forward multiples, NEVER single-quarter guidance ($43.50). Do NOT set unusable invalidation triggers like GM <50%.",
        "NVDA",    "NVDA Fact Sheet (as of Dec 2026): FY27 ends Jan 2027 (FY27 Consensus EPS ~$9.65 is nearly trailing). Use FY28 Consensus EPS $16.62 as the forward EPS (forward P/E = the anchor price divided by $16.62; compute it from the anchor, do not reuse an old multiple).",
        "ETH-USD", "ETH-USD Crypto Fact Sheet (as of Dec 2026): Use LIVE spot price only; NO corporate EPS/P/E/buybacks. Label perp funding rate (8h OI-weighted), total OI, and options OI vs volume clearly. Do NOT treat cached risk-reversal (-7.7) as fresh.",
        "BTC-USD", "BTC-USD Crypto Fact Sheet (as of Dec 2026): Use LIVE spot price only; NO corporate EPS/P/E/buybacks. Do NOT treat options max-pain ($52k) as a 30-day price magnet."
    );

    // Dated near-term catalysts scoped by ticker
    private static final List<Map<String, String>> DATED_CATALYSTS = List.of(
        Map.of("date", "2026-12-28", "tickers", "MU, MUU", "event", "MU ex-dividend ($0.15/sh)"),
        Map.of("date", "2026-12-28", "tickers", "MU, MUU, NVDA, NVDU, NVD", "event", "Chip stocks falling after Trump said (Dec 27) he will let the Export Controls Modernization Act become law without his signature"),
        Map.of("date", "2026-12-28", "tickers", "MU, MUU, NVDA, NVDU, NVD, ETH-USD, ETHD, ETHU", "event", "US military strike on Cuba announced (geopolitical headline risk)"),
        Map.of("date", "2026-12-28", "tickers", "ANT", "event", "Claude Desktop hidden device-check module ('Umber Finch') exposed by outside researchers: could read hardware IDs, Windows security settings, network details and input activity. Anthropic says it was an experiment against account farms, has switched it off, and that chats were not read; what data actually reached Anthropic is not established. Privacy and headline risk"),
        Map.of("date", "2027-01-01", "tickers", "MU, MUU, NVDA, NVDU, NVD", "event", "Export Controls Modernization Act becomes law (no presidential signature)"),
        Map.of("date", "2026-12-25", "tickers", "ETH-USD, ETHD, ETHU, BTC-USD, SBIT, BITU, MSTR, BMNR, HOOD", "event", "Coinbase confirmed an exploit of a deposit-processing bug (Dec 25): roughly $80-86M of corporate funds taken per on-chain trackers, customer funds said unaffected, bug patched. Headline and sentiment risk; the thief swapped much of it into ETH, so watch for selling pressure. Small next to ETH/BTC market size"),
        Map.of("date", "2026-12-28", "tickers", "ETH-USD, ETHD, ETHU, BTC-USD, SBIT, BITU", "event", "Coinbase (COIN) first trading session since the exploit; Glassnode warned BTC could lose about $41k if support breaks"),
        Map.of("date", "2027-01-18", "tickers", "ETH-USD, ETHD, ETHU", "event", "Stablecoin rules milestone"),
        Map.of("date", "2027-01-26", "tickers", "ETH-USD, ETHD, ETHU", "event", "Ethereum Glamsterdam upgrade")
    );

    private List<Map<String, String>> filterCatalysts(String ticker) {
        if (ticker == null || ticker.isBlank()) return DATED_CATALYSTS;
        // (list is kept in date order)
        String u = ticker.trim().toUpperCase();
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> c : DATED_CATALYSTS) {
            if (c.get("tickers").toUpperCase().contains(u)) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * Universe in long-term conviction order (best first). ANT stays last. The 2x watchlist below is sorted by this order.
     * Previous order (revert here and in application.yml if wanted): MU, NVDA, GOOG, NBIS, AVGO, MRVL, BMNR, ETH-USD, MSTR,
     * BTC-USD, GRAB, AMD, ROK, SOFI, MSFT, META, AMZN, ANET, VRT, HOOD, ARM, NFLX, AAPL, PLTR, CRWV, OKLO, IREN, BE, INTC,
     * SNDK, AMKR, SPCX, AIPO, VGT, ANT.
     */
    private static final List<String> WATCHLIST_TICKERS = List.of(
        "GOOG", "NVDA", "MSFT", "AVGO", "AMZN", "META", "MU", "VGT", "AIPO", "AMD", "ANET", "MRVL", "NBIS", "AAPL", "NFLX",
        "VRT", "ARM", "HOOD", "PLTR", "ROK", "BTC-USD", "ETH-USD", "SOFI", "GRAB", "MSTR", "INTC", "SNDK", "AMKR", "CRWV",
        "BE", "OKLO", "IREN", "BMNR", "SPCX", "ANT");

    /** Built-in defaults, used only when stooges.etfs is missing from application.yml. Format ETF:UNDERLYING:L or S. */
    private static final String DEFAULT_ETFS = "MUU:MU:L, MUZ:MU:S, NVDU:NVDA:L, NVD:NVDA:S, NBIG:NBIS:L, NBIZ:NBIS:S, GGLL:GOOG:L, "
        + "HOOG:HOOD:L, HOOZ:HOOD:S, ETHU:ETH-USD:L, ETHD:ETH-USD:S, BITU:BTC-USD:L, SBIT:BTC-USD:S";

    /** Per-ETF display notes (the price-level signal rules live in evaluateSignal). Unknown ETFs get an empty note. */
    private static final Map<String, String> ETF_NOTES = Map.ofEntries(
        Map.entry("MUU", "Hold 1,744.226 sh - $775 wall"),
        Map.entry("MUZ", "Defiance 2x short MU - hedge for a break below $748"),
        Map.entry("NVDU", "Hold 166.651 sh - S&P/export overhang"),
        Map.entry("NVD", "Fade zone $150-$152"),
        Map.entry("NBIG", "Trigger >$108"),
        Map.entry("NBIZ", "Tradr 2x short NBIS - fade below the $98-$100 shelf"),
        Map.entry("GGLL", "Starter zone $270-$275"),
        Map.entry("HOOG", "Reg hrs limit only"),
        Map.entry("HOOZ", "Defiance 2x short HOOD - hedge for a break below $70"),
        Map.entry("ETHU", "Trigger >$1,550-$1,600"),
        Map.entry("ETHD", "Hold 84 sh - stop ETH $1,600"),
        Map.entry("BITU", "2x Long BTC"),
        Map.entry("SBIT", "Inverse BTC hedge"));

    /** From application.yml: stooges.etfs, a comma-separated list of ETF:UNDERLYING:L|S. */
    @org.springframework.beans.factory.annotation.Value("${stooges.etfs:}")
    private String etfsConfig;
    private volatile List<Map<String, String>> watchlistCache;

    /** The 2x watchlist, ordered by universe rank of the underlying (Long before Short), rows numbered 1..N. */
    private List<Map<String, String>> leveragedList() {
        List<Map<String, String>> c = watchlistCache;
        if (c != null) return c;
        String cfg = (etfsConfig == null || etfsConfig.isBlank()) ? DEFAULT_ETFS : etfsConfig;
        List<Map<String, String>> items = new ArrayList<>();
        for (String part : cfg.split("[,\\n]")) {
            String[] f = part.trim().split(":");
            if (f.length < 3) continue;
            String etf = f[0].trim().toUpperCase(), und = f[1].trim().toUpperCase();
            boolean shortSide = f[2].trim().toUpperCase().startsWith("S");
            if (etf.isEmpty() || und.isEmpty()) continue;
            items.add(Map.of("etf", etf, "underlying", und, "direction", shortSide ? "2x Short" : "2x Long",
                "ah", "YES", "spreadNote", ETF_NOTES.getOrDefault(etf, "")));
        }
        List<String> rank = fullUniverse();
        items.sort(java.util.Comparator
            .comparingInt((Map<String, String> m) -> { int i = rank.indexOf(m.get("underlying")); return i < 0 ? Integer.MAX_VALUE : i; })
            .thenComparing(m -> m.get("direction").contains("Short") ? 1 : 0));
        List<Map<String, String>> out = new ArrayList<>();
        int n = 1;
        for (Map<String, String> m : items) {
            Map<String, String> r = new java.util.HashMap<>(m);
            r.put("row", String.valueOf(n++));
            out.add(Map.copyOf(r));
        }
        watchlistCache = List.copyOf(out);
        return watchlistCache;
    }

    public LiveBoardController(BoardProperties props) {
        this.props = props;
        this.restClient = RestClient.builder().build();
        loadBudgetState();
    }

    /** Configured universe first, then every watchlist ticker not already in it. */
    private List<String> fullUniverse() {
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        List<String> configured = props.getUniverse();
        if (configured != null) {
            for (String t : configured) {
                if (t != null && !t.isBlank()) all.add(t.trim().toUpperCase());
            }
        }
        all.addAll(WATCHLIST_TICKERS);
        return new ArrayList<>(all);
    }

    @GetMapping("/universe")
    public Map<String, Object> universe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("universe", fullUniverse());
        out.put("catalysts", DATED_CATALYSTS);
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    @GetMapping("/history")
    public List<Map<String, Object>> history() {
        List<Map<String, Object>> raw = loadHistory();
        try {
            return enrichHistory(raw);
        } catch (Exception e) {
            return raw;
        }
    }

    // ---- History enrichment: current price and realized prices, computed on read (nothing extra is stored)

    private static final Map<String, Integer> HORIZON_DAYS = Map.of("1d", 1, "7d", 7, "30d", 30, "6mo", 182, "1yr", 365, "1.5yr", 548, "2yr", 730);
    private record CloseSeries(java.util.TreeMap<java.time.LocalDate, Double> closes, long atMs) {}
    private final ConcurrentHashMap<String, CloseSeries> closeSeriesCache = new ConcurrentHashMap<>();

    private java.util.TreeMap<java.time.LocalDate, Double> closeSeries(String sym) {
        long now = System.currentTimeMillis();
        CloseSeries cs = closeSeriesCache.get(sym);
        if (cs != null && now - cs.atMs() < 10L * 60 * 1000) return cs.closes();
        java.util.TreeMap<java.time.LocalDate, Double> out = new java.util.TreeMap<>();
        String body = getText("https://query1.finance.yahoo.com/v8/finance/chart/" + sym + "?interval=1d&range=2y", 6000);
        if (body != null) {
            try { out = parseCloseSeries(mapper.readTree(body), sym.endsWith("-USD")); } catch (Exception ignored) {}
        }
        if (!out.isEmpty()) closeSeriesCache.put(sym, new CloseSeries(out, now));
        return out;
    }

    static java.util.TreeMap<java.time.LocalDate, Double> parseCloseSeries(com.fasterxml.jackson.databind.JsonNode root, boolean crypto) {
        java.util.TreeMap<java.time.LocalDate, Double> out = new java.util.TreeMap<>();
        var res = root.path("chart").path("result").path(0);
        var ts = res.path("timestamp");
        var cl = res.path("indicators").path("quote").path(0).path("close");
        java.time.ZoneId z = crypto ? java.time.ZoneOffset.UTC : java.time.ZoneId.of("America/New_York");
        if (ts.isArray() && cl.isArray()) {
            for (int i = 0; i < Math.min(ts.size(), cl.size()); i++) {
                if (cl.get(i).isNumber()) out.put(Instant.ofEpochSecond(ts.get(i).asLong()).atZone(z).toLocalDate(), cl.get(i).asDouble());
            }
        }
        return out;
    }

    /** "MUU/MU" -> MU, "ETH-USD (ETHD)" -> ETH-USD, "MU" -> MU. Null when it does not look like a symbol. */
    static String historySymbol(String ticker) {
        if (ticker == null) return null;
        String t = ticker.trim();
        int slash = t.indexOf('/');
        if (slash >= 0) t = t.substring(slash + 1);
        int paren = t.indexOf('(');
        if (paren > 0) t = t.substring(0, paren);
        t = t.trim().toUpperCase();
        return t.matches("[A-Z0-9.\\-^]{1,12}") ? t : null;
    }

    private static double round2d(double v) { return Math.round(v * 100.0) / 100.0; }

    // ---- grading: hit / near / miss, scaled to how much the stock normally moves over the horizon

    static final double HIT_SIGMA = 0.25;   // |error| within a quarter of a typical move for the horizon = HIT
    static final double NEAR_SIGMA = 0.50;  // within half = NEAR, beyond = MISS
    static final double FLAT_SIGMA = 0.10;  // a forecast within a tenth of a typical move of the anchor is "no direction"

    /** 20-day realized daily volatility from closes strictly before the entry date. Falls back to 3% when there is too little data. */
    static double dailySigma(java.util.TreeMap<java.time.LocalDate, Double> series, java.time.LocalDate entryDate) {
        List<Double> closes = new ArrayList<>();
        for (var en : series.headMap(entryDate, false).entrySet()) closes.add(en.getValue());
        int n = closes.size();
        if (n < 11) return 0.03;
        int from = Math.max(1, n - 20);
        double sum = 0, sumSq = 0; int k = 0;
        for (int i = from; i < n; i++) {
            if (closes.get(i - 1) <= 0 || closes.get(i) <= 0) continue;
            double r = Math.log(closes.get(i) / closes.get(i - 1));
            sum += r; sumSq += r * r; k++;
        }
        if (k < 5) return 0.03;
        double mean = sum / k;
        double var = Math.max(0, (sumSq - k * mean * mean) / (k - 1));
        double sd = Math.sqrt(var);
        return sd > 0 ? sd : 0.03;
    }

    /** UP / DOWN / FLAT for a price relative to the anchor, with "flat" meaning inside a tenth of a typical move for the horizon. */
    static String callOf(double price, double anchor, double sigmaDaily, int days) {
        double sigH = sigmaDaily * Math.sqrt(days) * 100.0;
        double pct = (price / anchor - 1.0) * 100.0;
        if (pct > FLAT_SIGMA * sigH) return "UP";
        if (pct < -FLAT_SIGMA * sigH) return "DOWN";
        return "FLAT";
    }

    /** Grade of one forecast against a realized price. */
    static Map<String, Object> gradeOne(double forecast, double actual, double anchor, double sigmaDaily, int days) {
        double sigH = sigmaDaily * Math.sqrt(days) * 100.0;
        double err = (forecast / actual - 1.0) * 100.0;
        double abs = Math.abs(err);
        String band = abs <= HIT_SIGMA * sigH ? "HIT" : abs <= NEAR_SIGMA * sigH ? "NEAR" : "MISS";
        String call = callOf(forecast, anchor, sigmaDaily, days);
        Boolean dirOk = null;
        if (!call.equals("FLAT")) {
            int ad = Double.compare(actual, anchor);
            if (ad != 0) dirOk = (call.equals("UP") && ad > 0) || (call.equals("DOWN") && ad < 0);
        }
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("errPct", round2d(err));
        g.put("band", band);
        g.put("tolPct", round2d(HIT_SIGMA * sigH));
        g.put("nearPct", round2d(NEAR_SIGMA * sigH));
        g.put("call", call);
        g.put("dirOk", dirOk);
        g.put("beatNaive", Math.abs(forecast - actual) < Math.abs(anchor - actual));
        return g;
    }

    /** Early read for a horizon that has not finished: did the price move the way the forecast called it, so far? */
    static Map<String, Object> trackOne(double forecast, double current, double anchor, double sigmaDaily, int days) {
        String call = callOf(forecast, anchor, sigmaDaily, days);
        double move = (current / anchor - 1.0) * 100.0;
        Boolean ok = null;
        double minMove = FLAT_SIGMA * sigmaDaily * 100.0; // ignore wiggles smaller than a tenth of a daily move
        if (!call.equals("FLAT") && Math.abs(move) >= minMove) ok = (call.equals("UP") && move > 0) || (call.equals("DOWN") && move < 0);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("call", call);
        t.put("movePct", round2d(move));
        t.put("dirOk", ok);
        return t;
    }

    // ---- intraday checkpoints (+1h, +4h after the run)

    private record IntraSeries(java.util.TreeMap<Long, Double> bars, long atMs) {}
    private final ConcurrentHashMap<String, IntraSeries> intraCache = new ConcurrentHashMap<>();

    private java.util.TreeMap<Long, Double> intradaySeries(String sym) {
        long now = System.currentTimeMillis();
        IntraSeries c = intraCache.get(sym);
        if (c != null && now - c.atMs() < 2L * 60 * 1000) return c.bars();
        java.util.TreeMap<Long, Double> out = new java.util.TreeMap<>();
        String body = getText("https://query1.finance.yahoo.com/v8/finance/chart/" + sym + "?interval=5m&range=1mo&includePrePost=true", 6000);
        if (body != null) {
            try { out = parseIntraday(mapper.readTree(body)); } catch (Exception ignored) {}
        }
        if (!out.isEmpty()) intraCache.put(sym, new IntraSeries(out, now));
        return out;
    }

    static java.util.TreeMap<Long, Double> parseIntraday(com.fasterxml.jackson.databind.JsonNode root) {
        java.util.TreeMap<Long, Double> out = new java.util.TreeMap<>();
        var res = root.path("chart").path("result").path(0);
        var ts = res.path("timestamp");
        var cl = res.path("indicators").path("quote").path(0).path("close");
        if (ts.isArray() && cl.isArray()) {
            for (int i = 0; i < Math.min(ts.size(), cl.size()); i++) {
                if (cl.get(i).isNumber() && cl.get(i).asDouble() > 0) out.put(ts.get(i).asLong(), cl.get(i).asDouble());
            }
        }
        return out;
    }

    /** Price about 1h and 4h after the run, only when that time has passed and a 5-minute bar exists within 15 minutes of it. */
    static List<Map<String, Object>> checkpoints(java.util.TreeMap<Long, Double> bars, long entryEpoch, double anchor, long nowSec) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (bars == null || bars.isEmpty() || anchor <= 0) return out;
        for (int hours : new int[]{1, 4}) {
            long target = entryEpoch + hours * 3600L;
            if (target > nowSec) continue;
            var en = bars.floorEntry(target);
            if (en == null || target - en.getKey() > 900) continue;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("label", "+" + hours + "h");
            c.put("price", round2d(en.getValue()));
            c.put("movePct", round2d((en.getValue() / anchor - 1.0) * 100.0));
            out.add(c);
        }
        return out;
    }

    /**
     * Open, mid-day (noon local) and close price for each trading day from the run's day through today, from 5-minute bars.
     * Stocks use New York time (open 9:30, close 16:00); crypto uses the UTC day. A slot appears only when its time has passed
     * and a bar sits within 15 minutes of it. beforeRun marks slots that happened before the forecast was made.
     */
    static List<Map<String, Object>> dayPrices(java.util.TreeMap<Long, Double> bars, Instant entry, java.time.ZoneId zone,
                                               boolean crypto, double anchor, long nowSec) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (bars == null || bars.isEmpty() || anchor <= 0 || entry == null) return out;
        java.time.LocalDate d = entry.atZone(zone).toLocalDate();
        java.time.LocalDate last = Instant.ofEpochSecond(nowSec).atZone(zone).toLocalDate();
        long entryEpoch = entry.getEpochSecond();
        for (int i = 0; i < 7 && !d.isAfter(last); i++, d = d.plusDays(1)) {
            if (!crypto && (d.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || d.getDayOfWeek() == java.time.DayOfWeek.SUNDAY)) continue;
            long openT = d.atTime(crypto ? java.time.LocalTime.MIDNIGHT : java.time.LocalTime.of(9, 30)).atZone(zone).toEpochSecond();
            long midT = d.atTime(12, 0).atZone(zone).toEpochSecond();
            long closeT = crypto ? d.plusDays(1).atStartOfDay(zone).toEpochSecond() : d.atTime(16, 0).atZone(zone).toEpochSecond();
            List<Map<String, Object>> slots = new ArrayList<>();
            if (openT <= nowSec) {
                var en = bars.ceilingEntry(openT);
                if (en != null && en.getKey() - openT <= 900) slots.add(slot("Open", en.getValue(), anchor, openT < entryEpoch));
            }
            if (midT <= nowSec) {
                var en = bars.floorEntry(midT);
                if (en != null && midT - en.getKey() <= 900) slots.add(slot("Mid-day", en.getValue(), anchor, midT < entryEpoch));
            }
            if (closeT <= nowSec) {
                var en = bars.floorEntry(closeT - 1);
                if (en != null && closeT - en.getKey() <= 900) slots.add(slot("Close", en.getValue(), anchor, closeT < entryEpoch));
            }
            if (slots.isEmpty()) continue;
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", d.toString());
            day.put("slots", slots);
            out.add(day);
        }
        return out;
    }

    private static Map<String, Object> slot(String label, double price, double anchor, boolean beforeRun) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("price", round2d(price));
        m.put("movePct", round2d((price / anchor - 1.0) * 100.0));
        m.put("beforeRun", beforeRun);
        return m;
    }

    // ---- Intraday session forecast: the agents predict the price at open / mid-day / close of one session ----
    static final String[] SESSION_KEYS = {"open", "midday", "close"};
    static final String[] SESSION_LABELS = {"Open", "Mid-day", "Close"};

    static long[] slotTimes(java.time.LocalDate d, boolean crypto, java.time.ZoneId z) {
        long openT = d.atTime(crypto ? java.time.LocalTime.MIDNIGHT : java.time.LocalTime.of(9, 30)).atZone(z).toEpochSecond();
        long midT = d.atTime(12, 0).atZone(z).toEpochSecond();
        long closeT = crypto ? d.plusDays(1).atStartOfDay(z).toEpochSecond() : d.atTime(16, 0).atZone(z).toEpochSecond();
        return new long[]{openT, midT, closeT};
    }

    static String slotClock(int i, boolean crypto) {
        return (i == 0 ? (crypto ? "00:00" : "9:30") : i == 1 ? "12:00" : (crypto ? "24:00" : "16:00")) + (crypto ? " UTC" : " ET");
    }

    /** Real price at slot i (open = first bar at/after the open; others = last bar at/before the time), or null if not reached or no bar nearby. */
    static Double slotActual(java.util.TreeMap<Long, Double> bars, int i, long t, long nowSec) {
        if (bars == null || bars.isEmpty() || t > nowSec) return null;
        var en = i == 0 ? bars.ceilingEntry(t) : bars.floorEntry(i == 2 ? t - 1 : t);
        if (en == null || Math.abs(en.getKey() - t) > 900) return null;
        return en.getValue();
    }

    private static boolean isWeekend(java.time.LocalDate d) {
        return d.getDayOfWeek() == java.time.DayOfWeek.SATURDAY || d.getDayOfWeek() == java.time.DayOfWeek.SUNDAY;
    }

    /** Which of open / mid-day / close of the target session are still ahead at run time. Stocks: today until the close, then the next weekday. Crypto: the current UTC day. */
    static Map<String, Object> sessionPlan(String sym, long nowSec) {
        boolean crypto = sym.endsWith("-USD");
        java.time.ZoneId z = crypto ? java.time.ZoneOffset.UTC : java.time.ZoneId.of("America/New_York");
        java.time.LocalDate d = Instant.ofEpochSecond(nowSec).atZone(z).toLocalDate();
        if (!crypto) {
            if (slotTimes(d, false, z)[2] <= nowSec) d = d.plusDays(1);
            while (isWeekend(d)) d = d.plusDays(1);
        }
        long[] t = slotTimes(d, crypto, z);
        List<Map<String, Object>> slots = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            if (t[i] <= nowSec) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", SESSION_KEYS[i]);
            m.put("label", SESSION_LABELS[i]);
            m.put("clock", slotClock(i, crypto));
            slots.add(m);
        }
        if (slots.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", d.toString());
        out.put("slots", slots);
        return out;
    }

    /** Real prices of the slots of one session that have already happened (key -> price). */
    static Map<String, Object> sessionActuals(String date, java.util.TreeMap<Long, Double> bars, boolean crypto, long nowSec) {
        Map<String, Object> out = new LinkedHashMap<>();
        java.time.ZoneId z = crypto ? java.time.ZoneOffset.UTC : java.time.ZoneId.of("America/New_York");
        long[] t = slotTimes(java.time.LocalDate.parse(date), crypto, z);
        for (int i = 0; i < 3; i++) {
            Double v = slotActual(bars, i, t[i], nowSec);
            if (v != null) out.put(SESSION_KEYS[i], round2d(v));
        }
        return out;
    }

    static String sessionNote(Map<String, Object> plan, String sym) {
        StringBuilder b = new StringBuilder("Also predict " + sym + "'s real traded price at these moments of the " + plan.get("date") + " session: ");
        List<?> slots = (List<?>) plan.get("slots");
        for (int i = 0; i < slots.size(); i++) {
            Map<?, ?> m = (Map<?, ?>) slots.get(i);
            if (i > 0) b.append("; ");
            b.append(m.get("key")).append(" = ").append(m.get("label")).append(" at ").append(m.get("clock"));
        }
        b.append(". (open = first price of the session, midday = 12:00 price, close = last price of the session.)");
        return b.toString();
    }

    /** Moves the session keys out of an agent's per-horizon maps into a separate sessionPrices map, so daily-horizon logic never sees them. */
    static Map<String, Object> splitSession(Map<String, Object> f, List<String> keys) {
        if (f == null) return null;
        Map<String, Object> out = new LinkedHashMap<>(f);
        Map<String, Object> sp = new LinkedHashMap<>();
        if (out.get("pricesByTimeframe") instanceof Map<?, ?> pm) {
            Map<Object, Object> copy = new LinkedHashMap<>(pm);
            for (String k : keys) { Object v = copy.remove(k); if (v != null) sp.put(k, v); }
            out.put("pricesByTimeframe", copy);
        }
        for (String field : new String[]{"directionCall", "sampleSpread"}) {
            if (out.get(field) instanceof Map<?, ?> m) {
                Map<Object, Object> copy = new LinkedHashMap<>(m);
                keys.forEach(copy::remove);
                out.put(field, copy);
            }
        }
        if (!sp.isEmpty()) out.put("sessionPrices", sp);
        return out;
    }

    /** History block for one run: which session, the blended (median across agents) slot forecasts, and each agent's own. Null if nobody gave a number. */
    static Map<String, Object> buildSessionForecast(Map<String, Object> plan, List<Map<String, Object>> forecasts) {
        if (plan == null) return null;
        Map<String, Object> cons = new LinkedHashMap<>();
        Map<String, Object> agents = new LinkedHashMap<>();
        for (String k : SESSION_KEYS) {
            List<BigDecimal> vals = new ArrayList<>();
            for (Map<String, Object> f : forecasts) {
                if (f == null || !(f.get("sessionPrices") instanceof Map<?, ?> sp) || sp.get(k) == null) continue;
                BigDecimal v;
                try { v = new BigDecimal(String.valueOf(sp.get(k)).trim()); } catch (NumberFormatException ex) { continue; }
                if (v.signum() <= 0) continue;
                vals.add(v);
                @SuppressWarnings("unchecked")
                Map<String, Object> am = (Map<String, Object>) agents.computeIfAbsent(String.valueOf(f.get("agentName")), n -> new LinkedHashMap<String, Object>());
                am.put(k, v.setScale(2, RoundingMode.HALF_UP));
            }
            if (!vals.isEmpty()) cons.put(k, medianOf(vals));
        }
        if (cons.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", plan.get("date"));
        out.put("slots", plan.get("slots"));
        out.put("consensus", cons);
        out.put("agents", agents);
        return out;
    }

    /** Predicted versus real for each predicted slot of a session forecast. Slots not reached yet are marked pending. */
    static List<Map<String, Object>> sessionCompare(Map<?, ?> sf, java.util.TreeMap<Long, Double> bars, java.time.ZoneId z,
                                                     double runAnchor, long nowSec) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (sf == null || !(sf.get("consensus") instanceof Map<?, ?> cons)) return out;
        boolean crypto = z.equals(java.time.ZoneOffset.UTC);
        java.time.LocalDate d;
        try { d = java.time.LocalDate.parse(String.valueOf(sf.get("date"))); } catch (Exception ex) { return out; }
        long[] t = slotTimes(d, crypto, z);
        Map<?, ?> agents = sf.get("agents") instanceof Map<?, ?> a ? a : Map.of();
        for (int i = 0; i < 3; i++) {
            Object c = cons.get(SESSION_KEYS[i]);
            if (c == null) continue;
            double pred;
            try { pred = Double.parseDouble(String.valueOf(c)); } catch (NumberFormatException ex) { continue; }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", SESSION_LABELS[i]);
            m.put("clock", slotClock(i, crypto));
            m.put("predicted", round2d(pred));
            Map<String, Object> per = new LinkedHashMap<>();
            for (Map.Entry<?, ?> ae : agents.entrySet()) {
                if (ae.getValue() instanceof Map<?, ?> am && am.get(SESSION_KEYS[i]) != null) per.put(String.valueOf(ae.getKey()), am.get(SESSION_KEYS[i]));
            }
            if (!per.isEmpty()) m.put("agents", per);
            Double act = slotActual(bars, i, t[i], nowSec);
            if (act != null) {
                m.put("actual", round2d(act));
                m.put("errPct", round2d((pred / act - 1.0) * 100.0));
                if (runAnchor > 0) m.put("beatStay", Math.abs(pred - act) < Math.abs(runAnchor - act));
            } else {
                m.put("pending", true);
            }
            out.add(m);
        }
        return out;
    }

    /** Adds currentPrice, grades (finished horizons), tracking (open horizons), checkpoints, and for Decide the next-close outcome. */
    static Map<String, Object> enrichOne(Map<String, Object> e, java.util.TreeMap<java.time.LocalDate, Double> series, double current,
                                         java.time.LocalDate today, java.time.ZoneId zone) {
        return enrichOne(e, series, current, today, zone, null, java.time.Instant.now().getEpochSecond());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> enrichOne(Map<String, Object> e, java.util.TreeMap<java.time.LocalDate, Double> series, double current,
                                         java.time.LocalDate today, java.time.ZoneId zone,
                                         java.util.TreeMap<Long, Double> intraday, long nowSec) {
        Map<String, Object> out = new LinkedHashMap<>(e);
        if (current > 0) out.put("currentPrice", round2d(current));
        Instant ts;
        try { ts = Instant.parse(String.valueOf(e.get("timestamp"))); } catch (Exception ex) { return out; }
        java.time.LocalDate entryDate = ts.atZone(zone).toLocalDate();
        java.time.LocalDate lastComplete = today.minusDays(1);
        double anchor;
        try { anchor = Double.parseDouble(String.valueOf(e.get("anchorPrice"))); } catch (NumberFormatException ex) { anchor = 0; }
        String tab = String.valueOf(e.get("tab"));
        double sigma = dailySigma(series, entryDate);

        if ("DECIDE".equals(tab)) {
            var next = series.higherEntry(entryDate);
            if (next != null && !next.getKey().isAfter(lastComplete) && anchor > 0) {
                double move = (next.getValue() / anchor - 1.0) * 100.0;
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("label", "Next close " + next.getKey());
                o.put("price", round2d(next.getValue()));
                o.put("movePct", round2d(move));
                String verdict = String.valueOf(e.get("verdict"));
                String result = verdict.equals("LONG") ? (move > 0 ? "HIT" : "MISS")
                    : verdict.equals("SHORT") ? (move < 0 ? "HIT" : "MISS") : "SAT_OUT";
                o.put("result", result);
                o.put("bigMove", Math.abs(move) >= 100.0 * sigma);
                out.put("outcome", o);
            }
        } else if (e.get("consensus") instanceof Map<?, ?> cons && anchor > 0) {
            Map<String, Object> actual = new LinkedHashMap<>();
            for (Object k : cons.keySet()) {
                Integer days = HORIZON_DAYS.get(String.valueOf(k));
                if (days == null) continue;
                java.time.LocalDate target = entryDate.plusDays(days);
                if (target.isAfter(lastComplete)) continue;
                var hit = series.ceilingEntry(target);
                if (hit != null && !hit.getKey().isAfter(lastComplete)
                    && java.time.temporal.ChronoUnit.DAYS.between(target, hit.getKey()) <= 5) {
                    actual.put(String.valueOf(k), round2d(hit.getValue()));
                }
            }
            if (!actual.isEmpty()) out.put("actualByHorizon", actual);

            Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
            rows.put("CONSENSUS", (Map<String, Object>) cons);
            if (e.get("agentTargets") instanceof Map<?, ?> at) {
                for (Map.Entry<?, ?> en : at.entrySet()) if (en.getValue() instanceof Map<?, ?> m) rows.put(String.valueOf(en.getKey()), (Map<String, Object>) m);
            }
            Map<String, Object> grades = new LinkedHashMap<>();
            Map<String, Object> tracking = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> row : rows.entrySet()) {
                Map<String, Object> g = new LinkedHashMap<>();
                Map<String, Object> t = new LinkedHashMap<>();
                for (Object k : cons.keySet()) {
                    String h = String.valueOf(k);
                    Integer days = HORIZON_DAYS.get(h);
                    Object fv = row.getValue().get(h);
                    if (days == null || fv == null) continue;
                    double f;
                    try { f = Double.parseDouble(String.valueOf(fv)); } catch (NumberFormatException ex) { continue; }
                    if (f <= 0) continue;
                    if (actual.containsKey(h)) {
                        g.put(h, gradeOne(f, Double.parseDouble(String.valueOf(actual.get(h))), anchor, sigma, days));
                    } else if (current > 0 && days <= 30) {
                        t.put(h, trackOne(f, current, anchor, sigma, days));
                    }
                }
                if (!g.isEmpty()) grades.put(row.getKey(), g);
                if (!t.isEmpty()) tracking.put(row.getKey(), t);
            }
            if (!grades.isEmpty()) out.put("grades", grades);
            if (!tracking.isEmpty()) out.put("tracking", tracking);
        }
        if (!"LONG_TERM".equals(tab) && anchor > 0) {
            List<Map<String, Object>> dps = dayPrices(intraday, ts, zone, zone.equals(java.time.ZoneOffset.UTC), anchor, nowSec);
            if (!dps.isEmpty()) out.put("dayPrices", dps);
            if (e.get("sessionForecast") instanceof Map<?, ?> sf) {
                List<Map<String, Object>> sc = sessionCompare(sf, intraday, zone, anchor, nowSec);
                if (!sc.isEmpty()) { out.put("sessionCompare", sc); out.put("sessionDate", sf.get("date")); }
            }
        }
        return out;
    }

    private List<Map<String, Object>> enrichHistory(List<Map<String, Object>> raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Double> cur = new java.util.HashMap<>();
        long nowSec = java.time.Instant.now().getEpochSecond();
        for (Map<String, Object> e : raw) {
            if ("GUT_CHECK".equals(String.valueOf(e.get("tab")))) { out.add(e); continue; }
            String sym = historySymbol(String.valueOf(e.get("ticker")));
            if (sym == null) { out.add(e); continue; }
            java.time.ZoneId z = sym.endsWith("-USD") ? java.time.ZoneOffset.UTC : java.time.ZoneId.of("America/New_York");
            double now = cur.computeIfAbsent(sym, s -> {
                try { return fetchLiveQuote(s, false).price().doubleValue(); } catch (Exception ex) { return 0.0; }
            });
            boolean wantIntra = !"LONG_TERM".equals(String.valueOf(e.get("tab")));
            // After the regular close the day's bar is final, so count it as complete (crypto's UTC day only ends at midnight UTC)
            java.time.LocalDate effToday = java.time.LocalDate.now(z);
            if (!sym.endsWith("-USD") && java.time.ZonedDateTime.now(z).toLocalTime().isAfter(java.time.LocalTime.of(16, 10))) effToday = effToday.plusDays(1);
            out.add(enrichOne(e, closeSeries(sym), now, effToday, z, wantIntra ? intradaySeries(sym) : null, nowSec));
        }
        return out;
    }

    @DeleteMapping("/history")
    public synchronized Map<String, Object> clearHistoryDelete() {
        return clearHistoryInternal();
    }

    @PostMapping("/history/clear")
    public synchronized Map<String, Object> clearHistoryPost() {
        return clearHistoryInternal();
    }

    private Map<String, Object> clearHistoryInternal() {
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(HISTORY_FILE.toFile(), new ArrayList<>());
            return Map.of("status", "cleared", "count", 0);
        } catch (Exception e) {
            return Map.of("status", "error", "message", e.getMessage());
        }
    }

    @GetMapping("/quote")
    public Map<String, Object> singleQuote(
            @RequestParam String symbol,
            @RequestParam(required = false, defaultValue = "false") boolean refresh) {
        String sym = symbol.trim().toUpperCase();
        QuoteResult q = fetchLiveQuote(sym, refresh);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", sym);
        out.put("price", q.price());
        out.put("source", q.source());
        out.put("regularClosePrice", q.regularClosePrice());
        if (q.afterHoursPrice() != null) out.put("afterHoursPrice", q.afterHoursPrice());
        out.put("asOf", q.asOf().toString());
        return out;
    }

    @GetMapping("/leveraged")
    public Map<String, Object> leveragedWatchlist(
            @RequestParam(required = false, defaultValue = "false") boolean refresh) {

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, QuoteResult> undCache = new LinkedHashMap<>();

        List<String> symbolsToFetch = new ArrayList<>();
        for (Map<String, String> item : leveragedList()) {
            symbolsToFetch.add(item.get("etf"));
            String und = item.get("underlying");
            if (!symbolsToFetch.contains(und)) {
                symbolsToFetch.add(und);
            }
        }
        Map<String, CompletableFuture<QuoteResult>> futures = new LinkedHashMap<>();
        for (String sym : symbolsToFetch) {
            futures.put(sym, CompletableFuture.supplyAsync(() -> fetchLiveQuote(sym, refresh), executor));
        }
        Map<String, QuoteResult> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<QuoteResult>> e : futures.entrySet()) {
            resolved.put(e.getKey(), e.getValue().join());
        }

        for (Map<String, String> item : leveragedList()) {
            String etf = item.get("etf");
            String und = item.get("underlying");
            QuoteResult etfQuote = resolved.get(etf);
            QuoteResult undQuote = resolved.get(und);
            undCache.put(und, undQuote);

            SignalResult sig = evaluateSignal(etf, und, undQuote.price().doubleValue());
            Map<String, Map<String, Object>> r5 = computeRollingMedianStats(etf + "/" + und, "TACTICAL", List.of("30d"), 5);
            if ("ETHU".equals(etf) && undQuote.price().doubleValue() >= 1550.0) {
                double pctAbove = (undQuote.price().doubleValue() - 1550.0) / 1550.0 * 100.0;
                if (pctAbove < 0.5) {
                    sig = new SignalResult("YELLOW", "Spot $" + undQuote.price() + " is within 0.5% of $1,550 trigger — waiting for clean break (>$1,558)");
                }
            }

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("row", item.get("row"));
            row.put("etf", etf);
            row.put("underlying", und);
            row.put("direction", item.get("direction"));
            row.put("etfPrice", etfQuote.price());
            row.put("etfSource", etfQuote.source());
            if (und.endsWith("-USD") && !"LIVE".equals(etfQuote.source()) && "LIVE".equals(undQuote.source())) {
                // Estimate Monday open gap: ETF_last * (1 + L * (ETH_live - ETH_ref) / ETH_ref)
                // Using $1,552.32 as a reference ETH anchor if needed; here we pass ethChangeNote
                double lev = item.get("direction").toLowerCase().contains("short") ? -2.0 : 2.0;
                BigDecimal ethRef = "BTC-USD".equals(und) ? BTC_REF_CLOSE : ETH_REF_CLOSE; // last regular close reference
                double ethChg = undQuote.price().subtract(ethRef)
                    .divide(ethRef, 6, RoundingMode.HALF_UP).doubleValue();
                BigDecimal indicative = etfQuote.price()
                    .multiply(BigDecimal.valueOf(Math.max(0.05, 1.0 + lev * ethChg)))
                    .setScale(2, RoundingMode.HALF_UP);
                row.put("indicativeEtfPrice", indicative);
                row.put("indicativeNote", "Est. open vs " + und + " ref $" + ethRef);
            }
            row.put("etfAsOf", etfQuote.asOf().toString());
            row.put("underlyingPrice", undQuote.price());
            row.put("undSource", undQuote.source());
            row.put("undAsOf", undQuote.asOf().toString());
            row.put("ahEligible", item.get("ah"));
            row.put("spreadNote", item.get("spreadNote"));
            row.put("noteType", "STATIC_NOTE");
            row.put("signal", sig.color());
            row.put("signalReason", sig.reason());
            rows.add(row);
        }

        List<Map<String, Object>> battles = List.of(
            buildBattle("MU",      undCache.get("MU").price(),      "$743-$755",      "$775-$778.65",  "5th rejection at $775 wall"),
            buildBattle("NVDA",    undCache.get("NVDA").price(),    "$132.45-$134",   "$140-$142",     "Bouncing vs. export/S&P overhang"),
            buildBattle("NBIS",    undCache.get("NBIS").price(),    "$88-$90.72",     "$98-$100 / $108","Pinned below broken $98-$100 shelf"),
            buildBattle("GOOG",    undCache.get("GOOG").price(),    "$270-$275",      "$290-$295",     "Quiet defense above starter zone"),
            buildBattle("HOOD",    undCache.get("HOOD").price(),    "$70-$72",        "$79-$81",       "Mid-range chop inside Dec band"),
            buildBattle("ETH-USD", undCache.get("ETH-USD").price(), "$1,476 / $1,376","$1,545-$1,600", "ETHD hedge open; stop at $1,600"),
            buildBattle("BTC-USD", undCache.get("BTC-USD").price(), "$44,877",        "$49,539",       "Holding green above $46k")
        );

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", Instant.now().toString());
        out.put("items", rows);
        out.put("battles", battles);
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    @PostMapping("/gut-check")
    @SuppressWarnings("unchecked")
    public Map<String, Object> gutCheck(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(required = false, defaultValue = "") String impulse,
            @RequestParam(required = false, defaultValue = "") String limitPrice) {

        String etfSym = etf.trim().toUpperCase();
        String undSym = underlying.trim().toUpperCase();

        QuoteResult etfQuote = fetchLiveQuote(etfSym, true);
        QuoteResult undQuote = fetchLiveQuote(undSym, true);
        BigDecimal etfPrice = etfQuote.price();
        BigDecimal undPrice = undQuote.price();

        SignalResult sig = evaluateSignal(etfSym, undSym, undPrice.doubleValue());
        String ruleNote = leveragedList().stream()
            .filter(m -> etfSym.equalsIgnoreCase(m.get("etf")))
            .map(m -> m.get("spreadNote"))
            .findFirst()
            .orElse("");

        boolean noImpulseProvided = impulse == null || impulse.trim().isEmpty();
        String cleanImpulse = noImpulseProvided
            ? "Quick risk check (no specific impulse entered)."
            : impulse.trim();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("etf", etfSym);
        payload.put("underlying", undSym);
        payload.put("direction", direction);
        payload.put("etfPrice", etfPrice);
        payload.put("undPrice", undPrice);
        payload.put("signal", sig.color());
        payload.put("signalReason", sig.reason());
        payload.put("ruleNote", ruleNote);
        payload.put("limitPrice", limitPrice.trim());
        payload.put("impulse", cleanImpulse);

        List<String> urls = props.getAgentUrls();
        List<Map<String, Object>> checks = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> {
                Map<String, Object> r = restClient.post()
                    .uri(url + "/api/agent/gut-check")
                    .body(payload)
                    .retrieve()
                    .body(Map.class);
                if (r != null) recordUsageFromResponse(r);
                return r;
            }, executor))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> c : checks) {
            String v = String.valueOf(c.getOrDefault("verdict", "BE_COOL")).toUpperCase();
            counts.merge(v, 1, Integer::sum);
        }

        // Compute distance to stop in daily sigma & touch probability
        double annualVol = ANNUAL_VOL_BY_ASSET.getOrDefault(undSym, undSym.endsWith("-USD") ? 0.60 : 0.50);
        double dailySigma = annualVol / Math.sqrt(365.0);
        double stop20Px = etfPrice.multiply(new BigDecimal("0.80")).doubleValue();
        double distToStopPct = Math.abs(etfPrice.doubleValue() - stop20Px) / Math.max(0.01, etfPrice.doubleValue());
        double undDistPct = "ETHD".equals(etfSym) && undPrice.doubleValue() > 0
            ? Math.max(0.0, (1600.0 - undPrice.doubleValue()) / undPrice.doubleValue())
            : distToStopPct / (direction.toLowerCase().contains("1x") ? 1.0 : 2.0);
        double dailySigmaAway = dailySigma > 0 ? undDistPct / dailySigma : 99.0;
        double touch1dPct = Math.min(99.9, Math.round(2.0 * normalCdf(-dailySigmaAway) * 1000.0) / 10.0);
        double touch7dPct = Math.min(99.9, Math.round(2.0 * normalCdf(-dailySigmaAway / Math.sqrt(7.0)) * 1000.0) / 10.0);
        // Deterministic verdict driven strictly by sigma distance to active stop & touch probability
        String consensusVerdict;
        if (dailySigmaAway <= 0.5 || touch1dPct >= 60.0) {
            consensusVerdict = "HARD_STOP";
        } else if (dailySigmaAway <= 1.2 || touch1dPct >= 30.0) {
            consensusVerdict = "TRIM";
        } else if (limitPrice != null && !limitPrice.trim().isEmpty()) {
            consensusVerdict = "STICK_WITH_LIMIT";
        } else {
            consensusVerdict = "BE_COOL";
        }

        double absLev = direction.toLowerCase().contains("1x") ? 1.0 : 2.0;
        double undMovePctForStop = 20.0 / absLev;

        runCount.incrementAndGet();
        saveBudgetState();
        appendGutCheckHistory(etfSym, undSym, etfPrice, undPrice, consensusVerdict, cleanImpulse, limitPrice.trim(), checks);

        long nowMs = System.currentTimeMillis();
        long oneHourAgoMs = nowMs - 3_600_000L;
        List<Map<String, Object>> recentChecks = new ArrayList<>();
        for (Map<String, Object> h : loadHistory()) {
            if (!"GUT_CHECK".equals(h.get("tab"))) continue;
            if (!etfSym.equalsIgnoreCase(String.valueOf(h.get("etf")))) continue;
            try {
                long tsMs = Instant.parse(String.valueOf(h.get("timestamp"))).toEpochMilli();
                if (tsMs >= oneHourAgoMs) {
                    recentChecks.add(h);
                }
            } catch (Exception ignored) {}
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("etf", etfSym);
        resp.put("underlying", undSym);
        resp.put("direction", direction);
        resp.put("etfPrice", etfPrice);
        resp.put("etfSource", etfQuote.source());
        resp.put("undPrice", undPrice);
        resp.put("undSource", undQuote.source());
        resp.put("asOf", Instant.now().toString());
        resp.put("signal", sig.color());
        resp.put("signalReason", sig.reason());
        resp.put("ruleNote", ruleNote);
        resp.put("limitPrice", limitPrice.trim());
        resp.put("impulse", cleanImpulse);
        resp.put("consensusVerdict", consensusVerdict);
        resp.put("undStopPct", round2(undMovePctForStop));
        resp.put("stop20Price", etfPrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP));
        resp.put("stopDistSigma1d", round2(dailySigmaAway));
        resp.put("touchStop1dPct", touch1dPct);
        resp.put("touchStop7dPct", touch7dPct);
        resp.put("noImpulseProvided", noImpulseProvided);
        resp.put("activeStopLabel", "ETHD".equals(etfSym) ? "User stop ETH $1,600 (~-5.7% on ETHD)" : "Panel -20% stop ($" + etfPrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP) + ")");
        resp.put("checks", checks);
        resp.put("checksLastHour", recentChecks.size());
        resp.put("recentChecks", recentChecks);
        resp.put("budget", buildBudgetSnapshot());
        return resp;
    }

    private SignalResult evaluateSignal(String etf, String underlying, double px) {
        return switch (etf) {
            case "MUU" -> px >= 850.24
                ? new SignalResult("GREEN", "In RH/Fidelity trim zone ($" + round2(px) + ")")
                : px <= 748.0
                    ? new SignalResult("RED", "Testing floor <$748 - hold, no add")
                    : new SignalResult("YELLOW", "Chopping below $775-$778.65 wall");
            case "NVDU" -> px >= 142.0
                ? new SignalResult("GREEN", "Reclaimed $142+ cleanly")
                : px <= 131.0
                    ? new SignalResult("RED", "Lost $131 support")
                    : new SignalResult("YELLOW", "S&P/export overhang under $140");
            case "NVD" -> px >= 150.0
                ? new SignalResult("GREEN", "Inside $150-$152 short-fade zone")
                : px <= 140.0
                    ? new SignalResult("RED", "Too low for short fade ($150-$152)")
                    : new SignalResult("YELLOW", "Below $150-$152 fade zone (" + round2(((150.0 - px) / px) * 100.0) + "% away)");
            case "NBIG" -> px >= 108.0
                ? new SignalResult("GREEN", "Breakout >$108 triggered")
                : px < 98.0
                    ? new SignalResult("RED", "Below broken $98-$100 shelf")
                    : new SignalResult("YELLOW", "Testing $98-$100 resistance");
            case "GGLL" -> px >= 270.0 && px <= 276.0
                ? new SignalResult("GREEN", "In $270-$275 starter zone")
                : px < 260.0
                    ? new SignalResult("RED", "Near 52w low ($255.83)")
                    : new SignalResult("YELLOW", "Above $275 dip-buy zone");
            case "HOOG" -> px >= 80.0
                ? new SignalResult("GREEN", "Cleared $80 breakout")
                : px < 70.0
                    ? new SignalResult("RED", "Lost $70 floor")
                    : new SignalResult("YELLOW", "Mid-range chop ($70-$80)");
            case "ETHD" -> px < 1545.0
                ? new SignalResult("GREEN", "Short working; stop at ETH $1,600")
                : px >= 1600.0
                    ? new SignalResult("RED", "STOP HIT - ETH >= $1,600")
                    : new SignalResult("YELLOW", "Approaching $1,600 stop alert");
            case "ETHU" -> px >= 1550.0
                ? new SignalResult("GREEN", "Breakout >$1,550 confirmed")
                : px <= 1480.0
                    ? new SignalResult("RED", "Fading toward $1,476 support")
                    : new SignalResult("YELLOW", "No-trade middle band ($1,480-$1,550)");
            case "SBIT" -> px < 44500.0
                ? new SignalResult("GREEN", "BTC broke below $44.5k support")
                : px > 48000.0
                    ? new SignalResult("RED", "BTC holding strong above $48k")
                    : new SignalResult("YELLOW", "BTC holding ~$46k mid-range");
            case "BITU" -> px >= 49000.0
                ? new SignalResult("GREEN", "BTC breakout >$49k")
                : px < 44500.0
                    ? new SignalResult("RED", "BTC lost $44.5k floor")
                    : new SignalResult("YELLOW", "Grinding inside $45k-$49k");
            case "MUZ" -> px < 748.0
                ? new SignalResult("GREEN", "MU lost $748 floor - short working")
                : px >= 775.0
                    ? new SignalResult("RED", "MU above $775 wall - short against the trend")
                    : new SignalResult("YELLOW", "MU between $748 and $775 - no edge");
            case "NBIZ" -> px < 88.0
                ? new SignalResult("GREEN", "NBIS broke below $88 - short working")
                : px >= 98.0
                    ? new SignalResult("RED", "NBIS reclaimed $98 - short against the trend")
                    : new SignalResult("YELLOW", "NBIS $88-$98 range - no edge");
            case "HOOZ" -> px < 70.0
                ? new SignalResult("GREEN", "HOOD lost $70 floor - short working")
                : px >= 80.0
                    ? new SignalResult("RED", "HOOD cleared $80 - short against the trend")
                    : new SignalResult("YELLOW", "HOOD $70-$80 chop - no edge");
            default -> new SignalResult("YELLOW", "Neutral watch");
        };
    }

    private Map<String, Object> buildBattle(String symbol, BigDecimal price, String support, String resistance, String note) {
        String sig = switch (symbol) {
            case "ETH-USD" -> price.doubleValue() >= 1600.0 ? "RED" : price.doubleValue() < 1545.0 ? "GREEN" : "YELLOW";
            case "MU" -> price.doubleValue() >= 850.24 ? "GREEN" : price.doubleValue() < 748.0 ? "RED" : "YELLOW";
            case "NBIS" -> price.doubleValue() >= 108.0 ? "GREEN" : price.doubleValue() < 98.0 ? "RED" : "YELLOW";
            case "GOOG" -> price.doubleValue() <= 275.0 && price.doubleValue() >= 270.0 ? "GREEN" : "YELLOW";
            case "NVDA" -> price.doubleValue() >= 150.0 ? "GREEN" : "YELLOW";
            default -> "YELLOW";
        };
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("symbol", symbol);
        b.put("price", price);
        b.put("support", support);
        b.put("resistance", resistance);
        b.put("note", note);
        b.put("signal", sig);
        return b;
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SuppressWarnings("unchecked")
    public SseEmitter streamRun(
            @RequestParam String ticker,
            @RequestParam String tab,
            @RequestParam(required = false, defaultValue = "6mo") String focusHorizon,
            @RequestParam(required = false, defaultValue = "5") int samples) {

        SseEmitter emitter = new SseEmitter(300_000L);
        final int sampleN = clampSamples(samples);
        String sym = ticker.trim().toUpperCase();

        executor.execute(() -> {
            try {
                if (props.isStrictUniverseOnly() && !fullUniverse().contains(sym)) {
                    sendSse(emitter, "error", Map.of("error", "Ticker not in strict Stooges universe: " + sym));
                    emitter.complete();
                    return;
                }

                QuoteResult quote = fetchLiveQuote(sym, true);
                BigDecimal anchorPrice = quote.regularClosePrice() != null ? quote.regularClosePrice() : quote.price();
                if (anchorPrice == null || anchorPrice.signum() <= 0) {
                    sendSse(emitter, "error", Map.of("error", "No live quote available for " + sym + ". Not running the council on a $0 price."));
                    emitter.complete();
                    return;
                }

                Map<String, BigDecimal> benchmarks = new LinkedHashMap<>();
                benchmarks.put("VIX", fetchLiveQuote("^VIX", false).price());
                benchmarks.put("SPX", fetchLiveQuote("^GSPC", false).price());
                benchmarks.put("QQQ", fetchLiveQuote("QQQ", false).price());

                // Tactical: Open / Mid / Close of the session (asked separately) plus 7d. Long Term: 30d, 6mo, 1yr, 1.5yr.
                List<String> horizons = tab.equals("LONG_TERM")
                    ? List.of("30d", "6mo", "1yr", "1.5yr")
                    : List.of("7d");

                Map<String, Object> initPayload = new LinkedHashMap<>();
                initPayload.put("ticker", sym);
                initPayload.put("tab", tab);
                initPayload.put("focusHorizon", focusHorizon);
                initPayload.put("anchorPrice", anchorPrice);
                initPayload.put("regularClosePrice", anchorPrice);
                if (quote.afterHoursPrice() != null) {
                    initPayload.put("afterHoursPrice", quote.afterHoursPrice());
                }
                initPayload.put("quoteSource", quote.source());
                initPayload.put("asOf", quote.asOf().toString());
                initPayload.put("benchmarks", benchmarks);
                initPayload.put("horizons", horizons);
                sendSse(emitter, "init", initPayload);

                String wave1Query = ("ETH-USD".equals(sym) && "TACTICAL".equals(tab))
                    ? "Ethereum ETH liquidation heatmap funding rate open interest Deribit max pain ETF flows Dec 2026"
                    : ("LONG_TERM".equals(tab)
                        ? sym + " FY2027 FY2028 earnings guidance gross margin peak cycle risk export controls 50 200 day moving average ex-dividend Dec 2026"
                        : sym + " post-earnings drawdown 50 200 day moving average death cross export controls Dec 2026");

                String ethFocus = ("ETH-USD".equals(sym) && "TACTICAL".equals(tab))
                    ? "For ETH-USD (crypto, NO corporate earnings/EPS/P/E): rely ONLY on derivatives, on-chain flows, perpetual funding rate, open interest, and options skew. Label Crypto Fear & Greed separately from VIX. Do NOT invent or repeat static support/resistance levels."
                    : "";

                // Code-fetched derivatives facts so all agents quote the same funding/OI/put-call/DVOL/F&G numbers
                String liveDirective = buildLiveFactsDirective(sym);

                List<String> urls = props.getAgentUrls();
                List<CompletableFuture<Map<String, Object>>> r1Futures = urls.stream()
                    .map(url -> CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> r = restClient.post()
                            .uri(url + "/api/agent/round1")
                            .body(Map.of(
                                "ticker", sym,
                                "tab", tab,
                                "currentPrice", anchorPrice,
                                "marketState", quote.source(),
                                "quoteAsOf", quote.asOf().toString(),
                                "wave1Query", wave1Query,
                                "ethScenarioPrompt", ethFocus,
                                "roleDirective", FACT_SHEETS.getOrDefault(sym, "") + liveDirective + trackRecord() + " If you are Agent_Quant, stress-test the bull case rigorously using technicals, valuation, and regulatory risks. Verify strike sanity on any options claim (e.g., do not cite a deep ITM put strike far above spot as a hedge)."
                            ))
                            .retrieve()
                            .body(Map.class);
                        if (r != null) {
                            recordUsageFromResponse(r);
                            sendSse(emitter, "round1", r);
                        }
                        return r;
                    }, executor))
                    .toList();

                List<Map<String, Object>> round1 = r1Futures.stream()
                    .map(CompletableFuture::join)
                    .filter(Objects::nonNull)
                    .toList();

                List<String> wave2Queries = round1.stream()
                    .map(r -> r.get("wave2SuggestedQuery"))
                    .filter(q -> q != null && !String.valueOf(q).isBlank())
                    .map(String::valueOf)
                    .toList();

                List<CompletableFuture<Map<String, Object>>> exFutures = new ArrayList<>();
                for (int i = 0; i < round1.size(); i++) {
                    final int idx = i;
                    Map<String, Object> asker = round1.get(idx);
                    String question = String.valueOf(asker.getOrDefault("questionToCouncil", "")).trim();
                    if (question.isEmpty()) continue;

                    int targetIdx = (idx + 1) % urls.size();
                    String targetUrl = urls.get(targetIdx);
                    Map<String, Object> targetR1 = round1.get(targetIdx);

                    exFutures.add(CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> reply = restClient.post()
                            .uri(targetUrl + "/api/agent/exchange")
                            .body(Map.of(
                                "ticker", sym,
                                "tab", tab,
                                "currentPrice", anchorPrice,
                                "fromAgent", String.valueOf(asker.get("agentName")),
                                "question", question,
                                "myRound1", String.valueOf(targetR1.getOrDefault("round1Message", ""))
                            ))
                            .retrieve()
                            .body(Map.class);
                        if (reply != null) {
                            recordUsageFromResponse(reply);
                            Map<String, Object> msg = Map.of(
                                "from", String.valueOf(asker.get("agentName")),
                                "to", String.valueOf(reply.get("agentName")),
                                "question", question,
                                "answer", String.valueOf(reply.get("answer"))
                            );
                            sendSse(emitter, "dialogue", msg);
                            return msg;
                        }
                        return null;
                    }, executor));
                }
                exFutures.forEach(CompletableFuture::join);

                // Tactical only: also ask for open / mid-day / close of the session that is still ahead
                final Map<String, Object> sessPlan = "LONG_TERM".equals(tab) ? null : sessionPlan(sym, java.time.Instant.now().getEpochSecond());
                final List<String> sessKeys = new ArrayList<>();
                if (sessPlan != null) for (Object o : (List<?>) sessPlan.get("slots")) sessKeys.add(String.valueOf(((Map<?, ?>) o).get("key")));
                final List<String> horizonsAll = new ArrayList<>(horizons);
                horizonsAll.addAll(sessKeys);
                final Map<String, Object> finBody = new LinkedHashMap<>();
                finBody.put("ticker", sym);
                finBody.put("tab", tab);
                finBody.put("currentPrice", anchorPrice);
                finBody.put("marketState", quote.source());
                finBody.put("wave2Queries", wave2Queries);
                finBody.put("ethScenarioPrompt", ethFocus);
                finBody.put("horizons", horizons);
                finBody.put("roleDirective", FACT_SHEETS.getOrDefault(sym, "") + liveDirective + trackRecord() + " Do NOT output smooth groupthink point forecasts. Include explicit Bear / Base / Bull range context bracketing spot, one coherent invalidation trigger, and state the EPS x P/E path behind your longest-horizon target. Speak in first person only.");
                if (sessPlan != null) {
                    finBody.put("sessionSlots", sessKeys);
                    finBody.put("sessionNote", sessionNote(sessPlan, sym));
                    // Slots of the same session that already happened cannot be predicted: send their real prices so the table can show them
                    try {
                        Map<String, Object> se = new LinkedHashMap<>();
                        se.put("date", sessPlan.get("date"));
                        se.put("actual", sessionActuals(String.valueOf(sessPlan.get("date")), intradaySeries(sym), sym.endsWith("-USD"), java.time.Instant.now().getEpochSecond()));
                        sendSse(emitter, "session", se);
                    } catch (Exception ignored) {}
                }

                List<CompletableFuture<Map<String, Object>>> finFutures = urls.stream()
                    .map(url -> CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> f = splitSession(finalizeSampled(url, finBody, horizonsAll, anchorPrice, sampleN), sessKeys);
                        if (f != null) sendSse(emitter, "forecast", f);
                        return f;
                    }, executor))
                    .toList();

                List<Map<String, Object>> forecasts = finFutures.stream()
                    .map(CompletableFuture::join)
                    .filter(Objects::nonNull)
                    .toList();

                Map<String, BigDecimal> consensus = calculateConsensus(forecasts, horizons);
                Map<String, Map<String, Object>> consensusStats = calculateConsensusStats(forecasts, horizons, anchorPrice, tab);
                runCount.incrementAndGet();
                saveBudgetState();
                Map<String, Object> sessionForecast = buildSessionForecast(sessPlan, forecasts);
                appendHistoryEntry(sym, tab, anchorPrice, consensus, forecasts, sessionForecast);

                Map<String, Map<String, Object>> rolling5 = computeRollingMedianStats(sym, tab, horizons, 5);
                List<String> validationFlags = new ArrayList<>(validateForecasts(forecasts, horizons, anchorPrice));
                validationFlags.addAll(optionsClaimFlags(forecasts, sym));
                Map<String, Object> donePayload = new LinkedHashMap<>();
                donePayload.put("consensus", consensus);
                donePayload.put("consensusStats", consensusStats);
                donePayload.put("rollingMedian5", rolling5);
                donePayload.put("validationFlags", validationFlags);
                donePayload.put("catalysts", filterCatalysts(sym));
                donePayload.put("budget", buildBudgetSnapshot());
                if (sessionForecast != null) donePayload.put("sessionForecast", sessionForecast);
                sendSse(emitter, "done", donePayload);
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }


    // ====================================================================== FORECAST SAMPLING (median of N)

    private static final int DEFAULT_FORECAST_SAMPLES = 5;
    private static final int MAX_FORECAST_SAMPLES = 7;
    private final java.util.concurrent.Semaphore finalizeGate = new java.util.concurrent.Semaphore(8);

    static int clampSamples(int n) { return Math.max(1, Math.min(MAX_FORECAST_SAMPLES, n)); }

    /**
     * Calls one agent's finalize endpoint n times in parallel and returns one forecast: per-horizon median price,
     * majority direction, and the prose of the sample closest to the medians. Returns null when every call failed.
     */
    private Map<String, Object> finalizeSampled(String url, Map<String, Object> body, List<String> horizons, BigDecimal anchor, int n) {
        List<CompletableFuture<Map<String, Object>>> calls = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    finalizeGate.acquire();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> f = restClient.post().uri(url + "/api/agent/finalize").body(body).retrieve().body(Map.class);
                    if (f != null) recordUsageFromResponse(f);
                    return f;
                } catch (Exception e) {
                    return null;
                } finally {
                    finalizeGate.release();
                }
            }, executor));
        }
        List<Map<String, Object>> samples = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> c : calls) {
            Map<String, Object> r = c.join();
            if (r != null) samples.add(r);
        }
        return medianForecast(samples, horizons, anchor);
    }

    private static BigDecimal medianOf(List<BigDecimal> vals) {
        List<BigDecimal> v = new ArrayList<>(vals);
        java.util.Collections.sort(v);
        int m = v.size();
        if (m == 0) return null;
        if (m % 2 == 1) return v.get(m / 2).setScale(2, RoundingMode.HALF_UP);
        return v.get(m / 2 - 1).add(v.get(m / 2)).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
    }

    /** Pure aggregation of repeated finalize samples for one agent. Package-private for tests. */
    static Map<String, Object> medianForecast(List<Map<String, Object>> samples, List<String> horizons, BigDecimal anchor) {
        List<Map<String, Object>> valid = new ArrayList<>();
        Map<String, Object> firstAny = null;
        for (Map<String, Object> s : samples) {
            if (s == null) continue;
            if (firstAny == null) firstAny = s;
            if (!(s.get("pricesByTimeframe") instanceof Map<?, ?> p)) continue;
            for (String h : horizons) {
                if (lookupHorizonPrice(p, h) != null) { valid.add(s); break; }
            }
        }
        if (valid.isEmpty()) return firstAny;

        Map<String, BigDecimal> med = new LinkedHashMap<>();
        Map<String, Object> spread = new LinkedHashMap<>();
        for (String h : horizons) {
            List<BigDecimal> vals = new ArrayList<>();
            for (Map<String, Object> s : valid) {
                Object v = lookupHorizonPrice((Map<?, ?>) s.get("pricesByTimeframe"), h);
                if (v == null) continue;
                try { vals.add(new BigDecimal(String.valueOf(v).trim())); } catch (NumberFormatException ignored) {}
            }
            if (vals.isEmpty()) continue;
            med.put(h, medianOf(vals));
            Map<String, Object> sp = new LinkedHashMap<>();
            sp.put("min", vals.stream().min(BigDecimal::compareTo).get().setScale(2, RoundingMode.HALF_UP));
            sp.put("max", vals.stream().max(BigDecimal::compareTo).get().setScale(2, RoundingMode.HALF_UP));
            sp.put("n", vals.size());
            spread.put(h, sp);
        }

        // Representative sample: the one whose own prices sit closest to the medians (its prose is shown)
        Map<String, Object> rep = valid.get(0);
        double best = Double.MAX_VALUE;
        for (Map<String, Object> s : valid) {
            double dist = 0;
            Map<?, ?> p = (Map<?, ?>) s.get("pricesByTimeframe");
            for (String h : med.keySet()) {
                Object v = lookupHorizonPrice(p, h);
                double m = med.get(h).doubleValue();
                if (v == null) { dist += 1.0; continue; }
                try { dist += Math.abs(new BigDecimal(String.valueOf(v).trim()).doubleValue() - m) / m; } catch (NumberFormatException e) { dist += 1.0; }
            }
            if (dist < best) { best = dist; rep = s; }
        }

        // Direction: majority of samples, then forced to agree with the median price versus the anchor
        Map<String, String> calls = new LinkedHashMap<>();
        for (String h : horizons) {
            if (!med.containsKey(h)) continue;
            int up = 0, down = 0, flat = 0;
            for (Map<String, Object> s : valid) {
                if (s.get("directionCall") instanceof Map<?, ?> dc && dc.get(h) != null) {
                    String d = String.valueOf(dc.get(h)).trim().toUpperCase();
                    if (d.equals("UP")) up++; else if (d.equals("DOWN")) down++; else if (d.equals("FLAT")) flat++;
                }
            }
            String d = (up > down && up > flat) ? "UP" : (down > up && down > flat) ? "DOWN" : "FLAT";
            if (anchor != null && anchor.signum() > 0) {
                int cmp = med.get(h).compareTo(anchor);
                if (d.equals("UP") && cmp <= 0) d = "FLAT";
                if (d.equals("DOWN") && cmp >= 0) d = "FLAT";
            }
            calls.put(h, d);
        }

        Map<String, Object> out = new LinkedHashMap<>(rep);
        out.put("pricesByTimeframe", med);
        out.put("directionCall", calls);
        out.put("samples", valid.size());
        out.put("samplesRequested", samples.size());
        out.put("sampleSpread", spread);
        return out;
    }

    private synchronized void sendSse(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException ignored) {
        }
    }


    // ====================================================================== 2x DECISION DESK

    private static final int DEFAULT_DECISION_SAMPLES = 5;
    private static final int MAX_DECISION_SAMPLES = 7;
    private static final double DECISION_MIN_MEAN_CONF = 65.0;
    private static final double DECISION_MIN_AGREE = 0.8;
    private static final double HOLD_DAYS = 2.0;
    // Last regular-session close of the crypto underlyings, used to estimate where the 2x ETFs will open. Update these each Friday close.
    private static final BigDecimal ETH_REF_CLOSE = new BigDecimal("1552.32");
    private static final BigDecimal BTC_REF_CLOSE = new BigDecimal("48303.89");
    private static final double ETHD_STOP_UNDERLYING = 1600.0;
    private static final long DERIV_CACHE_MS = 60_000L;

    private record SampleRun(boolean valid, DecisionLogic.Sample sample, List<Map<String, Object>> round1,
                             List<Map<String, Object>> round2, List<String> flags) {}

    private record DerivCache(Map<String, String> facts, long atMs) {}
    private final ConcurrentHashMap<String, DerivCache> derivCache = new ConcurrentHashMap<>();

    @PostMapping("/decide")
    public Map<String, Object> decideEtf(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(defaultValue = "Mon open -> Tue close") String holdWindow,
            @RequestParam(defaultValue = "5") int samples) {

        String etfSym = etf.trim().toUpperCase();
        String undSym = underlying.trim().toUpperCase();
        int nSamples = Math.max(1, Math.min(MAX_DECISION_SAMPLES, samples));
        boolean crypto = undSym.endsWith("-USD");
        double dpy = crypto ? 365.0 : 252.0;

        // ---- ETF pair for this underlying, derived from the watchlist (null-safe)
        String longEtf = null, shortEtf = null;
        for (Map<String, String> item : leveragedList()) {
            if (!undSym.equals(item.get("underlying"))) continue;
            String dir = String.valueOf(item.get("direction")).toLowerCase();
            if (dir.contains("short") && shortEtf == null) shortEtf = item.get("etf");
            if (dir.contains("long") && longEtf == null) longEtf = item.get("etf");
        }
        boolean clickedIsShort = direction != null && direction.toLowerCase().contains("short");
        if (longEtf == null && !clickedIsShort) longEtf = etfSym;
        if (shortEtf == null && clickedIsShort) shortEtf = etfSym;

        // ---- Quotes
        QuoteResult undQuote = fetchLiveQuote(undSym, true);
        BigDecimal undPrice = undQuote.price();
        QuoteResult longQuote = longEtf != null ? fetchLiveQuote(longEtf, true) : null;
        QuoteResult shortQuote = shortEtf != null ? fetchLiveQuote(shortEtf, true) : null;
        // A paired ETF with no usable price (new or illiquid ticker, feed down) is treated as not available, never shown as $0.00. The ETF you clicked and any ETF you hold are always kept.
        if (longQuote != null && !etfSym.equals(longEtf) && !HELD_SHARES.containsKey(longEtf) && (longQuote.price() == null || longQuote.price().signum() <= 0)) { longQuote = null; longEtf = null; }
        if (shortQuote != null && !etfSym.equals(shortEtf) && !HELD_SHARES.containsKey(shortEtf) && (shortQuote.price() == null || shortQuote.price().signum() <= 0)) { shortQuote = null; shortEtf = null; }

        double spot = undPrice.doubleValue();

        // ---- Live facts fetched by code (best effort). Never estimated by agents.
        List<Double> closes = fetchDailyCloses(undSym);
        Map<String, String> deriv = crypto ? fetchDerivFacts(undSym) : Map.of();
        String dvolText = crypto ? deriv.getOrDefault("dvol", "UNAVAILABLE") : "n/a (equity)";
        double dvolNum = crypto ? leadingNumber(deriv.get("dvol")) : Double.NaN;
        double realizedPct = DecisionLogic.realizedVolPct(closes, dpy);

        // ---- Risk vol = highest of assumed, 20d realized and market implied, so a hot stock is not under-estimated
        double assumedVol = ANNUAL_VOL_BY_ASSET.getOrDefault(undSym, crypto ? 0.60 : 0.50);
        double annualVol = DecisionLogic.riskVol(assumedVol, realizedPct, dvolNum);
        String volSource = DecisionLogic.riskVolSource(assumedVol, realizedPct, dvolNum);
        double dailySigma = annualVol / Math.sqrt(dpy);
        double decay2d = DecisionLogic.decayPct(2.0, annualVol, HOLD_DAYS, dpy);
        String volBreakdown = "assumed " + round2(assumedVol * 100.0) + "% | 20d realized "
            + (Double.isNaN(realizedPct) ? "UNAVAILABLE" : round2(realizedPct) + "%") + " | DVOL "
            + (Double.isNaN(dvolNum) ? (crypto ? "UNAVAILABLE" : "n/a") : round2(dvolNum) + "%");
        String priceFacts = DecisionLogic.priceAction(closes, dpy);
        String maFacts = DecisionLogic.maSummary(closes);

        // ---- Risk strips (display only; agents never see held shares or stops)
        double shortDist = "ETH-USD".equals(undSym) && "ETHD".equals(shortEtf) && spot > 0
            ? Math.max(0.0, (ETHD_STOP_UNDERLYING - spot) / spot) : 0.10;
        boolean shortStopIsPrice = "ETH-USD".equals(undSym) && "ETHD".equals(shortEtf);
        double shortSigmaAway = DecisionLogic.sigmaAway(shortDist, annualVol, HOLD_DAYS, dpy);
        double shortTouch1d = DecisionLogic.touchPct(shortDist, annualVol, 1.0, dpy);
        double shortTouch2d = DecisionLogic.touchPct(shortDist, annualVol, HOLD_DAYS, dpy);
        BigDecimal shortHeldQty = shortEtf == null ? BigDecimal.ZERO : HELD_SHARES.getOrDefault(shortEtf, BigDecimal.ZERO);
        double shortPx = shortQuote == null ? 0.0 : etfValuationPx(shortEtf, undSym, true, shortQuote, undQuote);
        double shortLossAtStopUsd = shortQuote == null ? 0.0
            : shortHeldQty.doubleValue() * shortPx * Math.min(1.0, 2.0 * shortDist);
        int shortOddsInN = shortTouch2d > 0 ? Math.max(1, (int) Math.round(100.0 / shortTouch2d)) : 999;

        double longDist = 0.10;
        double longSigmaAway = DecisionLogic.sigmaAway(longDist, annualVol, HOLD_DAYS, dpy);
        double longTouch2d = DecisionLogic.touchPct(longDist, annualVol, HOLD_DAYS, dpy);
        int longOddsInN = longTouch2d > 0 ? Math.max(1, (int) Math.round(100.0 / longTouch2d)) : 999;
        BigDecimal longHeldQty = longEtf == null ? BigDecimal.ZERO : HELD_SHARES.getOrDefault(longEtf, BigDecimal.ZERO);
        double longPx = longQuote == null ? 0.0 : etfValuationPx(longEtf, undSym, false, longQuote, undQuote);
        double longLossAtStopUsd = longQuote == null ? 0.0
            : longHeldQty.doubleValue() * longPx * Math.min(1.0, 2.0 * longDist);
        String shortRiskText = (shortStopIsPrice ? "stop ETH $1,600" : "panel -20% stop") + ": " + round2(shortTouch2d)
            + "% 2d touch, est loss ≈ $" + round2(shortLossAtStopUsd) + " (risk, not direction)";
        String longRiskText = "panel -20% stop: " + round2(longTouch2d) + "% 2d touch, est loss ≈ $" + round2(longLossAtStopUsd)
            + " (risk, not direction)";

        // ---- DISPLAY fact sheet: original keys, so the UI renders exactly as before
        Map<String, Object> displaySheet = new LinkedHashMap<>();
        displaySheet.put("F1_asOf", Instant.now().toString());
        displaySheet.put("F2_underlying", undSym + " $" + undPrice + " (" + undQuote.source() + ")");
        displaySheet.put("F3_annualIV_DVOL", round2(annualVol * 100.0) + "% risk vol used for the odds below (" + volSource + " is highest; "
            + volBreakdown + "; NOT market IV unless it says DVOL). Daily 1σ = " + round2(dailySigma * 100.0) + "%. | " + priceFacts + " | " + maFacts);
        List<String> pairNames = new ArrayList<>();
        if (longEtf != null) pairNames.add(longEtf);
        if (shortEtf != null) pairNames.add(shortEtf);
        displaySheet.put("F4_2xDecay_2d_both_ETFs", round2(decay2d) + "% (hurts "
            + (pairNames.size() > 1 ? "BOTH " + String.join(" and ", pairNames) : String.join("", pairNames)) + "; never an edge)");
        if (longEtf != null && longQuote != null) {
            displaySheet.put("F5_longRiskStrip_" + longEtf, "$" + longQuote.price() + " (" + longQuote.source() + (Math.abs(longPx - longQuote.price().doubleValue()) > 0.005 ? ", indicated open ≈ $" + round2(longPx) : "") + ") | panel -20% stop (underlying -10%): "
                + round2(longSigmaAway) + "σ away, " + round2(longTouch2d) + "% 2d touch (about 1 in " + longOddsInN + ")");
        }
        if (shortEtf != null && shortQuote != null) {
            displaySheet.put("F6_shortRiskStrip_" + shortEtf, "$" + shortQuote.price() + " (" + shortQuote.source() + (Math.abs(shortPx - shortQuote.price().doubleValue()) > 0.005 ? ", indicated open ≈ $" + round2(shortPx) : "") + ") | held: " + shortHeldQty + " sh | "
                + (shortStopIsPrice ? "stop ETH $1,600: " : "panel -20% stop: ")
                + round2(shortSigmaAway) + "σ away, " + round2(shortTouch2d) + "% 2d touch (about 1 in " + shortOddsInN
                + "), est loss at stop ≈ $" + round2(shortLossAtStopUsd) + " | touch odds are risk, NOT direction");
        }
        if (longEtf == null) displaySheet.put("F5_noLongEtf", "No 2x long ETF for " + undSym + " on your watchlist.");
        if (shortEtf == null) displaySheet.put("F6_noInverseEtf", "No inverse ETF for " + undSym + " on your watchlist, so a SHORT verdict has no instrument here.");
        displaySheet.put("F7_overnightGapRule", "Fidelity 2x ETFs cannot trigger stops overnight; they gap at the 9:30 AM ET open.");
        displaySheet.put("F8_catalysts", filterCatalysts(undSym));
        Map<String, Object> equityCtx = new LinkedHashMap<>();
        equityCtx.put("VIX", fetchLiveQuote("^VIX", false).price());
        equityCtx.put("SPX", fetchLiveQuote("^GSPC", false).price());
        equityCtx.put("QQQ", fetchLiveQuote("QQQ", false).price());
        displaySheet.put("F9_equityContextOnly_NOT_cryptoVol", equityCtx);

        // ---- AGENT fact sheet: position-blind (no shares, no stop, no ETF names), symmetric risk, code-fetched live facts
        Map<String, Object> agentSheet = new LinkedHashMap<>();
        agentSheet.put("F1_asOf", Instant.now().toString());
        agentSheet.put("F2_underlying", undSym + " $" + undPrice + " (" + undQuote.source() + ")");
        agentSheet.put("F3_volatility", "Risk vol " + round2(annualVol * 100.0) + "% annualized (" + volSource + " is the highest input). Inputs: "
            + volBreakdown + ". Only DVOL is a market-implied figure. Daily 1σ = " + round2(dailySigma * 100.0) + "%.");
        agentSheet.put("F4_2xDecay_2d", round2(decay2d) + "% over " + (int) HOLD_DAYS + " days. Hurts a 2x long AND a 2x inverse ETF equally; it is not directional.");
        agentSheet.put("F5_noiseLadder_2d", DecisionLogic.noiseLadder(annualVol, HOLD_DAYS, dpy, 2.0, 5.0, 10.0));
        agentSheet.put("F6_executionRules", "Regular hours only; orders cannot trigger overnight and gap at the 9:30 AM ET open. Hold window: " + holdWindow + ".");
        agentSheet.put("F7_catalysts", agentCatalysts(undSym));
        Map<String, Object> macroCtx = new LinkedHashMap<>(equityCtx);
        macroCtx.putAll(fetchRatesFacts());
        agentSheet.put("F8_equityContextOnly_NOT_cryptoVol", macroCtx);
        Map<String, String> eqOpt = crypto ? null : fetchEquityOptionsFacts(undSym, undPrice.doubleValue());
        agentSheet.put("F9_derivatives", crypto
            ? Map.of(
                "source", "Deribit only (single venue; NOT market-wide aggregates)",
                "perpFunding8h", deriv.getOrDefault("funding", "UNAVAILABLE"),
                "perpOpenInterest", deriv.getOrDefault("oi", "UNAVAILABLE"),
                "optionsPutCallOI_allExpiries", deriv.getOrDefault("putCallAll", "UNAVAILABLE"),
                "optionsPutCallOI_frontExpiry", deriv.getOrDefault("putCallFront", "UNAVAILABLE"),
                "howToReadPutCall", PUT_CALL_NOTE)
            : (eqOpt != null
                ? Map.of(
                    "source", "Yahoo Finance options chain, ONE expiry only (delayed feed; NOT market-wide; NO gamma or dealer data)",
                    "expiry", eqOpt.get("expiry"),
                    "optionsPutCallOI_thatExpiry", eqOpt.get("putCallOI"),
                    "optionsPutCallVolume_thatExpiry", eqOpt.get("putCallVol"),
                    "atmImpliedVol_thatExpiry", eqOpt.get("atmIV"),
                    "howToReadPutCall", PUT_CALL_NOTE)
                : "UNAVAILABLE for this equity (options feed failed). No derivatives data is supplied."));
        agentSheet.put("F10_sentiment", crypto
            ? "Crypto Fear & Greed (alternative.me): " + deriv.getOrDefault("fng", "UNAVAILABLE")
            : "UNAVAILABLE for this underlying");
        agentSheet.put("F11_priceAction", priceFacts + " | " + maFacts);
        String sheetText = agentSheet.toString();

        // ---- Run N independent debates in parallel; invalid samples are excluded, never coerced to FLAT 50
        List<String> urls = props.getAgentUrls();
        List<CompletableFuture<SampleRun>> futures = new ArrayList<>();
        for (int i = 0; i < nSamples; i++) {
            final long delayMs = 350L * i;
            futures.add(CompletableFuture.supplyAsync(() -> {
                try { Thread.sleep(delayMs); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                return runDecisionSample(undSym, holdWindow, agentSheet, sheetText, spot, urls);
            }, executor));
        }
        List<SampleRun> runs = futures.stream().map(CompletableFuture::join).toList();
        List<DecisionLogic.Sample> validSamples = new ArrayList<>();
        List<SampleRun> validRuns = new ArrayList<>();
        for (SampleRun r : runs) {
            if (r.valid()) { validSamples.add(r.sample()); validRuns.add(r); }
        }

        DecisionLogic.Result agg = DecisionLogic.aggregate(validSamples, nSamples, DECISION_MIN_MEAN_CONF, DECISION_MIN_AGREE);
        String verdict = agg.verdict();

        // Representative sample: first agreeing sample for a trade verdict, otherwise the first valid sample
        SampleRun rep = validRuns.isEmpty() ? null : validRuns.get(Math.min(agg.representativeIndex(), validRuns.size() - 1));
        List<Map<String, Object>> repR1 = rep != null ? rep.round1() : List.of();
        List<Map<String, Object>> repR2 = rep != null ? rep.round2() : List.of();

        // ---- Judge: LLM states only the crux. Flags and minority report are built by code.
        String fallbackCrux = undSym + " closes the window above its starting price $" + undPrice + " (LONG correct) or below it (SHORT correct).";
        String crux = fallbackCrux;
        if (rep != null && !urls.isEmpty()) {
            try {
                Map<String, Object> judgeRaw = postAgent(urls.get(0), "judge", Map.of(
                    "ticker", undSym, "holdWindow", holdWindow, "factSheet", agentSheet, "round2", repR2));
                if (judgeRaw != null) {
                    recordUsageFromResponse(judgeRaw);
                    String c = String.valueOf(judgeRaw.getOrDefault("crux", "")).trim();
                    if (!c.isEmpty() && !c.endsWith("?") && DecisionLogic.unsourcedNumbers(c, sheetText, spot).isEmpty()) {
                        crux = c;
                    }
                }
            } catch (Exception ignored) {}
        }
        List<String> flagged = new ArrayList<>();
        if (rep != null) flagged.addAll(rep.flags());
        if (agg.validSamples() < nSamples) {
            flagged.add((nSamples - agg.validSamples()) + " of " + nSamples + " samples were invalid (failed or unparseable model output) and were excluded.");
        }
        Map<String, Object> judge = new LinkedHashMap<>();
        judge.put("crux", crux);
        judge.put("flaggedClaims", flagged);
        judge.put("minorityReport", buildMinorityReport(validSamples, verdict, agg));

        // ---- Red-team dissent: Quant's own counter case, not the majority's argument
        String redTeamDissent = "";
        if (rep != null && !"NO_TRADE".equals(verdict)) {
            Map<String, Object> q = null;
            for (Map<String, Object> r : repR2) {
                if (String.valueOf(r.getOrDefault("agentName", "")).contains("Quant")) q = r;
            }
            if (q != null && agg.redTeamBites()) {
                redTeamDissent = "RED TEAM (" + q.get("stance") + ", counter strength " + q.get("counterStrength") + "): " + q.get("strongestOpposing");
            }
        }
        String sizeHint = "NO_TRADE".equals(verdict) ? "N/A" : agg.sizeHint();

        // ---- Position action for the clicked ETF
        String positionAction = buildPositionAction(etfSym, clickedIsShort, verdict, sizeHint, shortEtf, longEtf,
            shortRiskText, shortTouch2d, longRiskText, longTouch2d);
        positionAction = positionAction + " | " + DecisionLogic.tapeRead(closes);

        // ---- Log to history (stance:confidence per agent so the history UI renders cleanly)
        runCount.incrementAndGet();
        saveBudgetState();
        Map<String, Object> agentTargets = new LinkedHashMap<>();
        for (Map<String, Object> r : repR2) {
            agentTargets.put(String.valueOf(r.get("agentName")), Map.of("stance", String.valueOf(r.get("stance")), "conf", String.valueOf(r.get("confidence"))));
        }
        appendDecisionHistory(undSym, etfSym, undPrice, verdict, sizeHint, nSamples, agg, agentTargets);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("etf", etfSym);
        out.put("underlying", undSym);
        out.put("holdWindow", holdWindow);
        out.put("verdict", verdict);
        out.put("majorityLabel", agg.majorityLabel());
        out.put("sizeHint", sizeHint);
        out.put("redTeamDissent", redTeamDissent);
        out.put("meanConfidence", round2(agg.meanConf()));
        out.put("samples", nSamples);
        out.put("validSamples", agg.validSamples());
        out.put("sampleVerdicts", agg.sampleVerdicts());
        out.put("positionAction", positionAction);
        out.put("factSheet", displaySheet);
        out.put("agentFactSheet", agentSheet);
        out.put("round1", repR1);
        out.put("round2", repR2);
        out.put("judge", judge);
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    /** Catalysts for agents: no ETF tickers (position-blind) and each one labeled by distance from today. */
    private List<Map<String, Object>> agentCatalysts(String und) {
        List<Map<String, Object>> out = new ArrayList<>();
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        for (Map<String, String> c : filterCatalysts(und)) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("date", c.get("date"));
            e.put("event", c.get("event"));
            try {
                long days = java.time.temporal.ChronoUnit.DAYS.between(today, java.time.LocalDate.parse(c.get("date")));
                e.put("daysFromToday", days);
                e.put("relevance", days < 0 ? "PAST" : days <= 7 ? "INSIDE 7-DAY HORIZON"
                    : "OUTSIDE HOLD WINDOW (irrelevant unless a mechanism acts inside the window)");
            } catch (Exception ex) {
                e.put("relevance", "UNKNOWN DATE");
            }
            out.add(e);
        }
        if (out.isEmpty()) {
            Map<String, Object> none = new LinkedHashMap<>();
            none.put("event", "No dated catalysts on file for this underlying");
            out.add(none);
        }
        return out;
    }

    /** ETF price to value positions at: the estimated open for crypto ETFs whose last quote is stale, otherwise the last quote. */
    private double etfValuationPx(String etf, String und, boolean etfIsShort, QuoteResult etfQ, QuoteResult undQ) {
        double last = etfQ.price().doubleValue();
        if (und.endsWith("-USD") && !"LIVE".equals(etfQ.source()) && "LIVE".equals(undQ.source())) {
            BigDecimal ref = "BTC-USD".equals(und) ? BTC_REF_CLOSE : ETH_REF_CLOSE;
            double chg = undQ.price().subtract(ref).divide(ref, 6, RoundingMode.HALF_UP).doubleValue();
            return last * Math.max(0.05, 1.0 + (etfIsShort ? -2.0 : 2.0) * chg);
        }
        return last;
    }

    /** US rates and dollar index, code-fetched. A 0.00 quote means the lookup failed. */
    private Map<String, String> fetchRatesFacts() {
        Map<String, String> m = new LinkedHashMap<>();
        String[][] items = {{"US10Y", "^TNX", "% yield"}, {"US13WeekBill", "^IRX", "% yield"}, {"DollarIndex", "DX-Y.NYB", ""}};
        for (String[] it : items) {
            String v = "UNAVAILABLE";
            try {
                BigDecimal px = fetchLiveQuote(it[1], false).price();
                if (px != null && px.signum() > 0) v = px.toPlainString() + it[2] + " (Yahoo " + it[1] + ")";
            } catch (Exception ignored) {}
            m.put(it[0], v);
        }
        return m;
    }

    /** One full debate: Round 1 (all agents) then Round 2 (all agents). Any failed or invalid agent turn invalidates the sample. */
    private SampleRun runDecisionSample(String undSym, String holdWindow, Map<String, Object> agentSheet, String sheetText, double spot, List<String> urls) {
        List<String> flags = new ArrayList<>();
        try {
            Map<String, Object> r1Payload = Map.of("ticker", undSym, "holdWindow", holdWindow, "factSheet", agentSheet);
            List<Map<String, Object>> r1 = callAllAgents(urls, "decide-r1", r1Payload);
            if (r1 == null) return new SampleRun(false, null, List.of(), List.of(), flags);

            Map<String, Object> r2Payload = Map.of("ticker", undSym, "holdWindow", holdWindow, "factSheet", agentSheet, "round1", r1);
            List<Map<String, Object>> r2 = callAllAgents(urls, "decide-r2", r2Payload);
            if (r2 == null) return new SampleRun(false, null, r1, List.of(), flags);

            String macroStance = null, fundStance = null, quantStance = null;
            int macroConf = 0, fundConf = 0, quantConf = 0, counter = 0;
            for (Map<String, Object> r : r2) {
                String name = String.valueOf(r.getOrDefault("agentName", ""));
                String st = String.valueOf(r.getOrDefault("stance", "FLAT")).toUpperCase();
                int cf = parseIntSafe(r.get("confidence"));
                if (name.contains("Macro")) { macroStance = st; macroConf = cf; }
                else if (name.contains("Fundamentals")) { fundStance = st; fundConf = cf; }
                else if (name.contains("Quant")) { quantStance = st; quantConf = cf; counter = parseIntSafe(r.get("counterStrength")); }
            }
            if (macroStance == null || fundStance == null || quantStance == null) {
                return new SampleRun(false, null, r1, r2, flags);
            }

            // Code validators over every agent's text
            for (Map<String, Object> r : r1) {
                String who = String.valueOf(r.getOrDefault("agentName", "?"));
                String text = String.valueOf(r.getOrDefault("bullets", "")) + " " + r.getOrDefault("invalidation", "");
                for (String bad : DecisionLogic.unsourcedNumbers(text, sheetText, spot)) {
                    flags.add(who + " R1 cites a number not in the fact sheet: " + bad);
                }
                if (DecisionLogic.touchUsedAsDirection(text)) {
                    flags.add(who + " R1 uses stop/touch odds as directional evidence (they are symmetric risk).");
                }
            }
            for (Map<String, Object> r : r2) {
                String who = String.valueOf(r.getOrDefault("agentName", "?"));
                String text = String.valueOf(r.getOrDefault("rebuttalOrUpdate", "")) + " " + r.getOrDefault("strongestOpposing", "");
                for (String bad : DecisionLogic.unsourcedNumbers(text, sheetText, spot)) {
                    flags.add(who + " R2 cites a number not in the fact sheet: " + bad);
                }
                if (DecisionLogic.touchUsedAsDirection(text)) {
                    flags.add(who + " R2 uses stop/touch odds as directional evidence (they are symmetric risk).");
                }
            }
            DecisionLogic.Sample s = new DecisionLogic.Sample(macroStance, macroConf, fundStance, fundConf, quantStance, quantConf, counter);
            return new SampleRun(true, s, r1, r2, flags);
        } catch (Exception e) {
            System.err.println("DECISION SAMPLE FAILED: " + e.getMessage());
            return new SampleRun(false, null, List.of(), List.of(), flags);
        }
    }

    /** Calls every agent in parallel. Returns null if any call failed or came back with valid=false. */
    private List<Map<String, Object>> callAllAgents(List<String> urls, String path, Map<String, Object> payload) {
        List<CompletableFuture<Map<String, Object>>> fs = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> postAgent(url, path, payload), executor))
            .toList();
        List<Map<String, Object>> out = new ArrayList<>();
        boolean ok = true;
        for (CompletableFuture<Map<String, Object>> f : fs) {
            Map<String, Object> r = f.join();
            if (r == null) { ok = false; continue; }
            recordUsageFromResponse(r);
            if (!Boolean.TRUE.equals(r.get("valid"))) ok = false;
            out.add(r);
        }
        return ok ? out : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> postAgent(String baseUrl, String path, Map<String, Object> payload) {
        try {
            return restClient.post()
                .uri(baseUrl + "/api/agent/" + path)
                .body(payload)
                .retrieve()
                .body(Map.class);
        } catch (Exception e) {
            System.err.println("AGENT CALL FAILED " + baseUrl + "/" + path + ": " + e.getMessage());
            return null;
        }
    }

    private int parseIntSafe(Object o) {
        if (o == null) return 0;
        try { return (int) Math.round(Double.parseDouble(String.valueOf(o))); } catch (NumberFormatException e) { return 0; }
    }

    private String buildMinorityReport(List<DecisionLogic.Sample> valid, String verdict, DecisionLogic.Result agg) {
        if (valid.isEmpty()) return "No valid samples.";
        int longs = 0, shorts = 0, none = 0;
        for (DecisionLogic.Sample s : valid) {
            switch (DecisionLogic.sampleOutcome(s)) {
                case "LONG" -> longs++;
                case "SHORT" -> shorts++;
                default -> none++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Across ").append(valid.size()).append(" valid samples: LONG ").append(longs).append(", SHORT ").append(shorts)
          .append(", no voter agreement ").append(none).append(".");
        if ("NO_TRADE".equals(verdict)) {
            sb.append(" No side met the ").append((int) (DECISION_MIN_AGREE * 100)).append("% agreement and mean-confidence-").append((int) DECISION_MIN_MEAN_CONF).append(" bar, so the honest answer is that there is no edge.");
        } else {
            int against = "LONG".equals(verdict) ? shorts + none : longs + none;
            sb.append(against == 0 ? " No sample dissented." : " " + against + " sample(s) did not support " + verdict + ".");
        }
        return sb.toString();
    }

    private String buildPositionAction(String etfSym, boolean clickedIsShort, String verdict, String sizeHint, String shortEtf, String longEtf,
                                       String shortRiskText, double shortTouch2d, String longRiskText, double longTouch2d) {
        BigDecimal clickedQty = HELD_SHARES.getOrDefault(etfSym, BigDecimal.ZERO);
        BigDecimal shortQty = shortEtf == null ? BigDecimal.ZERO : HELD_SHARES.getOrDefault(shortEtf, BigDecimal.ZERO);
        BigDecimal longQty = longEtf == null ? BigDecimal.ZERO : HELD_SHARES.getOrDefault(longEtf, BigDecimal.ZERO);
        // The verdict is about the underlying; map it onto the held ETF on either side of the pair
        String heldEtf = null;
        BigDecimal heldQty = BigDecimal.ZERO;
        boolean heldIsShort = false;
        if (clickedQty.compareTo(BigDecimal.ZERO) > 0) {
            heldEtf = etfSym; heldQty = clickedQty; heldIsShort = clickedIsShort;
        } else if (shortQty.compareTo(BigDecimal.ZERO) > 0) {
            heldEtf = shortEtf; heldQty = shortQty; heldIsShort = true;
        } else if (longQty.compareTo(BigDecimal.ZERO) > 0) {
            heldEtf = longEtf; heldQty = longQty;
        }
        String clickedSide = clickedIsShort ? "SHORT" : "LONG";
        if (heldEtf == null) {
            if ("NO_TRADE".equals(verdict)) return "NO TRADE — no edge for " + etfSym + " this window; stay out.";
            return verdict.equals(clickedSide)
                ? "Council supports " + verdict + " (" + sizeHint + " size) via " + etfSym + ". You hold none; this is a new entry decision."
                : "Council supports " + verdict + ", the OPPOSITE of " + etfSym + ". No position held.";
        }
        double heldTouch = heldIsShort ? shortTouch2d : longTouch2d;
        boolean stopRisk = heldTouch >= 40.0;
        String stopText = " | " + (heldIsShort ? shortRiskText : longRiskText);
        String heldSide = heldIsShort ? "SHORT" : "LONG";
        if ("NO_TRADE".equals(verdict)) {
            return "NO CHANGE — council sees no edge. HOLD " + heldQty + " sh " + heldEtf + stopText
                + (stopRisk ? " | Stop is more likely than not to be touched by noise alone: decide the stop level on risk, not on the council." : "");
        }
        if (verdict.equals(heldSide)) {
            if (stopRisk) return "SUPPORTS " + heldSide + " but stop is near: HOLD " + heldQty + " sh " + heldEtf + ", do NOT add" + stopText;
            return "SUPPORTS position (" + sizeHint + " size): HOLD " + heldQty + " sh " + heldEtf + "; add only within " + sizeHint + " size" + stopText;
        }
        return "OPPOSES position: council says " + verdict + " while you hold " + heldSide + " " + heldQty + " sh " + heldEtf + ". Consider trimming/cutting" + stopText;
    }

    private synchronized void appendDecisionHistory(String undSym, String etfSym, BigDecimal undPrice, String verdict, String sizeHint,
                                                    int nSamples, DecisionLogic.Result agg, Map<String, Object> agentTargets) {
        try {
            List<Map<String, Object>> list = new ArrayList<>(loadHistory());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("ticker", undSym + " (" + etfSym + ")");
            entry.put("tab", "DECIDE");
            entry.put("anchorPrice", undPrice);
            entry.put("verdict", verdict);
            entry.put("sizeHint", sizeHint);
            entry.put("samples", nSamples);
            entry.put("validSamples", agg.validSamples());
            entry.put("sampleVerdicts", agg.sampleVerdicts());
            entry.put("consensus", Map.of("verdict", verdict));
            entry.put("agentTargets", agentTargets);
            list.add(entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(HISTORY_FILE.toFile(), list);
        } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------------- code-fetched live facts (best effort, never invented)

    private String getText(String url, long timeoutMs) {
        try {
            return CompletableFuture.supplyAsync(() -> restClient.get().uri(url).header("User-Agent", "Mozilla/5.0").retrieve().body(String.class), executor)
                .orTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                .join();
        } catch (Exception e) {
            return null;
        }
    }

    private List<Double> fetchDailyCloses(String symbol) {
        String body = getText("https://query1.finance.yahoo.com/v8/finance/chart/" + symbol + "?interval=1d&range=1y", 6000);
        List<Double> out = new ArrayList<>();
        if (body == null) return out;
        try {
            var closes = mapper.readTree(body).path("chart").path("result").path(0).path("indicators").path("quote").path(0).path("close");
            if (closes.isArray()) {
                for (var c : closes) {
                    if (!c.isNull() && c.isNumber()) out.add(c.asDouble());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    /** Deribit funding/OI/put-call/DVOL and alternative.me Fear and Greed. Missing values stay UNAVAILABLE. */
    private Map<String, String> fetchDerivFacts(String undSym) {
        DerivCache cached = derivCache.get(undSym);
        long now = System.currentTimeMillis();
        if (cached != null && now - cached.atMs() < DERIV_CACHE_MS) return cached.facts();
        String cur = undSym.startsWith("BTC") ? "BTC" : "ETH";
        Map<String, String> f = new LinkedHashMap<>();
        for (String k : List.of("funding", "oi", "putCallAll", "putCallFront", "dvol", "fng")) f.put(k, "UNAVAILABLE");

        CompletableFuture<String> tickerF = CompletableFuture.supplyAsync(() -> getText("https://www.deribit.com/api/v2/public/ticker?instrument_name=" + cur + "-PERPETUAL", 6000), executor);
        CompletableFuture<String> bookF = CompletableFuture.supplyAsync(() -> getText("https://www.deribit.com/api/v2/public/get_book_summary_by_currency?currency=" + cur + "&kind=option", 6000), executor);
        long endMs = now, startMs = now - 3L * 24 * 3600 * 1000;
        CompletableFuture<String> dvolF = CompletableFuture.supplyAsync(() -> getText("https://www.deribit.com/api/v2/public/get_volatility_index_data?currency=" + cur
            + "&start_timestamp=" + startMs + "&end_timestamp=" + endMs + "&resolution=3600", 6000), executor);
        CompletableFuture<String> fngF = CompletableFuture.supplyAsync(() -> getText("https://api.alternative.me/fng/?limit=1", 6000), executor);

        try {
            String t = tickerF.join();
            if (t != null) {
                var res = mapper.readTree(t).path("result");
                if (res.has("funding_8h")) f.put("funding", String.format(java.util.Locale.ROOT, "%.4f", res.path("funding_8h").asDouble() * 100.0) + "% per 8h (Deribit perp)");
                if (res.has("open_interest")) f.put("oi", String.format("%,.0f", res.path("open_interest").asDouble()) + " USD contracts (Deribit perp)");
            }
        } catch (Exception ignored) {}
        try {
            String b = bookF.join();
            if (b != null) {
                double putOi = 0, callOi = 0, fPut = 0, fCall = 0;
                String front = null;
                long frontTs = Long.MAX_VALUE;
                var arr = mapper.readTree(b).path("result");
                java.util.regex.Pattern p = java.util.regex.Pattern.compile("^[A-Z]+-([0-9]+[A-Z]{3}[0-9]+)-[0-9.]+-([CP])$");
                java.time.format.DateTimeFormatter fmt = new java.time.format.DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("dMMMyy").toFormatter(java.util.Locale.ENGLISH);
                java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
                Map<String, double[]> byExp = new LinkedHashMap<>();
                if (arr.isArray()) {
                    for (var o : arr) {
                        Matcher m = p.matcher(o.path("instrument_name").asText(""));
                        if (!m.find()) continue;
                        double oi = o.path("open_interest").asDouble(0);
                        boolean put = "P".equals(m.group(2));
                        if (put) putOi += oi; else callOi += oi;
                        double[] pc = byExp.computeIfAbsent(m.group(1), k -> new double[2]);
                        pc[put ? 0 : 1] += oi;
                    }
                    for (Map.Entry<String, double[]> e : byExp.entrySet()) {
                        try {
                            java.time.LocalDate d = java.time.LocalDate.parse(e.getKey(), fmt);
                            long daysOut = d.toEpochDay() - today.toEpochDay();
                            if (daysOut >= 3) {
                                long ts = d.toEpochDay();
                                if (ts < frontTs) { frontTs = ts; front = e.getKey() + ", " + daysOut + " days out"; fPut = e.getValue()[0]; fCall = e.getValue()[1]; }
                            }
                        } catch (Exception ignored) {}
                    }
                }
                if (callOi > 0) f.put("putCallAll", round2(putOi / callOi) + " (Deribit open interest, all expiries)");
                if (front != null && fCall > 0) f.put("putCallFront", round2(fPut / fCall) + " (Deribit open interest, nearest expiry at least 3 days out: " + front + ")");
            }
        } catch (Exception ignored) {}
        try {
            String d = dvolF.join();
            if (d != null) {
                var data = mapper.readTree(d).path("result").path("data");
                if (data.isArray() && data.size() > 0) {
                    var last = data.get(data.size() - 1);
                    if (last.isArray() && last.size() >= 5) f.put("dvol", round2(last.get(4).asDouble()) + " (Deribit DVOL, annualized %, latest hourly close)");
                }
            }
        } catch (Exception ignored) {}
        try {
            String g = fngF.join();
            if (g != null) {
                var d0 = mapper.readTree(g).path("data").path(0);
                if (d0.has("value")) f.put("fng", d0.path("value").asText() + " (" + d0.path("value_classification").asText("") + ")");
            }
        } catch (Exception ignored) {}
        derivCache.put(undSym, new DerivCache(f, now));
        return f;
    }

    // ---------------------------------------------------------------- equity options (Yahoo, best effort, one expiry)

    private record OptCache(Map<String, String> facts, long atMs) {}
    private final ConcurrentHashMap<String, OptCache> optionsCache = new ConcurrentHashMap<>();
    private volatile String yahooCookie;
    private volatile String yahooCrumb;
    private volatile long yahooAuthAtMs;
    private volatile long optionsFailUntilMs;
    private static final String BROWSER_UA = "Mozilla/5.0";

    private synchronized boolean ensureYahooCrumb() {
        long now = System.currentTimeMillis();
        if (yahooCrumb != null && now - yahooAuthAtMs < 30L * 60 * 1000) return true;
        try {
            java.net.http.HttpClient hc = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(4)).followRedirects(java.net.http.HttpClient.Redirect.NORMAL).build();
            java.net.http.HttpResponse<String> r1 = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://fc.yahoo.com"))
                .timeout(java.time.Duration.ofSeconds(5)).header("User-Agent", BROWSER_UA).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
            StringBuilder ck = new StringBuilder();
            for (String sc : r1.headers().allValues("set-cookie")) {
                String nv = sc.split(";", 2)[0].trim();
                if (!nv.isEmpty()) { if (ck.length() > 0) ck.append("; "); ck.append(nv); }
            }
            if (ck.length() == 0) return false;
            java.net.http.HttpResponse<String> r2 = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://query1.finance.yahoo.com/v1/test/getcrumb"))
                .timeout(java.time.Duration.ofSeconds(5)).header("User-Agent", BROWSER_UA).header("Cookie", ck.toString()).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
            String crumb = r2.body() == null ? "" : r2.body().trim();
            if (r2.statusCode() != 200 || crumb.isEmpty() || crumb.length() > 40 || crumb.contains("<") || crumb.contains(" ")) return false;
            yahooCookie = ck.toString();
            yahooCrumb = crumb;
            yahooAuthAtMs = now;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String yahooGet(String url) {
        try {
            java.net.http.HttpClient hc = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(4)).build();
            java.net.http.HttpResponse<String> r = hc.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(6)).header("User-Agent", BROWSER_UA).header("Cookie", yahooCookie == null ? "" : yahooCookie).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? r.body() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Put/call for the nearest expiry at least 3 days out, from Yahoo. Null when the feed fails (negative-cached for 10 minutes). */
    private Map<String, String> fetchEquityOptionsFacts(String sym, double spot) {
        long now = System.currentTimeMillis();
        OptCache c = optionsCache.get(sym);
        if (c != null && now - c.atMs() < 5L * 60 * 1000) return c.facts();
        if (now < optionsFailUntilMs) return null;
        Map<String, String> facts = null;
        try {
            if (ensureYahooCrumb()) {
                String enc = java.net.URLEncoder.encode(yahooCrumb, java.nio.charset.StandardCharsets.UTF_8);
                String first = yahooGet("https://query2.finance.yahoo.com/v7/finance/options/" + sym + "?crumb=" + enc);
                if (first != null) {
                    var exps = mapper.readTree(first).path("optionChain").path("result").path(0).path("expirationDates");
                    long today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay();
                    long pick = -1;
                    if (exps.isArray()) {
                        for (var e : exps) {
                            long ts = e.asLong();
                            if (ts / 86400 - today >= 3) { pick = ts; break; }
                        }
                    }
                    if (pick > 0) {
                        String second = yahooGet("https://query2.finance.yahoo.com/v7/finance/options/" + sym + "?date=" + pick + "&crumb=" + enc);
                        if (second != null) facts = parseOptionsChain(mapper.readTree(second), spot, today);
                    }
                }
            }
        } catch (Exception ignored) {}
        if (facts == null) {
            optionsFailUntilMs = now + 10L * 60 * 1000;
            return null;
        }
        optionsCache.put(sym, new OptCache(facts, now));
        return facts;
    }

    /** Parses one Yahoo options-chain response (single expiry). Returns null when it has no usable open interest. */
    static Map<String, String> parseOptionsChain(com.fasterxml.jackson.databind.JsonNode root, double spot, long todayEpochDay) {
        var opt = root.path("optionChain").path("result").path(0).path("options").path(0);
        long exp = opt.path("expirationDate").asLong(0);
        var calls = opt.path("calls");
        var puts = opt.path("puts");
        if (exp <= 0 || !calls.isArray() || !puts.isArray()) return null;
        double cOi = 0, pOi = 0, cVol = 0, pVol = 0;
        double bestStrikeGap = Double.MAX_VALUE, atmStrike = Double.NaN;
        for (var o : calls) {
            cOi += o.path("openInterest").asDouble(0);
            cVol += o.path("volume").asDouble(0);
            double k = o.path("strike").asDouble(Double.NaN);
            if (!Double.isNaN(k) && Math.abs(k - spot) < bestStrikeGap) { bestStrikeGap = Math.abs(k - spot); atmStrike = k; }
        }
        for (var o : puts) {
            pOi += o.path("openInterest").asDouble(0);
            pVol += o.path("volume").asDouble(0);
        }
        if (cOi <= 0) return null;
        double ivSum = 0;
        int ivN = 0;
        if (!Double.isNaN(atmStrike)) {
            for (var arr : new com.fasterxml.jackson.databind.JsonNode[]{calls, puts}) {
                for (var o : arr) {
                    if (Math.abs(o.path("strike").asDouble(-1) - atmStrike) < 1e-9) {
                        double iv = o.path("impliedVolatility").asDouble(0);
                        if (iv >= 0.05 && iv <= 5.0) { ivSum += iv; ivN++; }
                    }
                }
            }
        }
        long days = exp / 86400 - todayEpochDay;
        String when = java.time.LocalDate.ofEpochDay(exp / 86400) + ", " + days + " days out";
        Map<String, String> m = new LinkedHashMap<>();
        m.put("expiry", when);
        m.put("putCallOI", String.format(java.util.Locale.ROOT, "%.2f", pOi / cOi) + " (Yahoo open interest, expiry " + when + ")");
        m.put("putCallVol", cVol > 0 ? String.format(java.util.Locale.ROOT, "%.2f", pVol / cVol) + " (Yahoo volume, same expiry, latest session)" : "UNAVAILABLE");
        m.put("atmIV", ivN > 0 ? String.format(java.util.Locale.ROOT, "%.1f", 100.0 * ivSum / ivN) + "% (Yahoo at-the-money implied vol, same expiry; delayed and noisy)" : "UNAVAILABLE");
        return m;
    }

    // ---------------------------------------------------------------- forecast accuracy (agents vs reality vs "price stays put")

    @GetMapping("/accuracy")
    public Map<String, Object> accuracy() {
        return accuracyStats(history());
    }

    /** Per agent and horizon: error vs the realized close, error of the naive "no change from anchor" forecast, bias and direction hit rate. */
    static Map<String, Object> accuracyStats(List<Map<String, Object>> enriched) {
        Map<String, double[]> acc = new LinkedHashMap<>(); // n, sumAbsErr, sumAbsNaive, sumSignedErr, dirN, dirHits, closer
        for (Map<String, Object> e : enriched) {
            String tab = String.valueOf(e.get("tab"));
            if (!(e.get("actualByHorizon") instanceof Map<?, ?> actual) || "DECIDE".equals(tab)) continue;
            double anchor;
            try { anchor = Double.parseDouble(String.valueOf(e.get("anchorPrice"))); } catch (NumberFormatException ex) { continue; }
            if (anchor <= 0) continue;
            Map<String, Object> rows = new LinkedHashMap<>();
            if (e.get("agentTargets") instanceof Map<?, ?> at) {
                for (Map.Entry<?, ?> en : at.entrySet()) if (en.getValue() instanceof Map<?, ?> m) rows.put(String.valueOf(en.getKey()), m);
            }
            if (e.get("consensus") instanceof Map<?, ?> cm) rows.put("CONSENSUS", cm);
            for (Map.Entry<String, Object> row : rows.entrySet()) {
                Map<?, ?> targets = (Map<?, ?>) row.getValue();
                for (Map.Entry<?, ?> a : actual.entrySet()) {
                    String h = String.valueOf(a.getKey());
                    double act, f;
                    try {
                        act = Double.parseDouble(String.valueOf(a.getValue()));
                        Object fv = targets.get(h);
                        if (fv == null) continue;
                        f = Double.parseDouble(String.valueOf(fv));
                    } catch (NumberFormatException ex) { continue; }
                    if (act <= 0 || f <= 0) continue;
                    double err = (f / act - 1.0) * 100.0;
                    double naive = (anchor / act - 1.0) * 100.0;
                    double[] s = acc.computeIfAbsent(row.getKey() + "|" + h, k -> new double[7]);
                    s[0]++; s[1] += Math.abs(err); s[2] += Math.abs(naive); s[3] += err;
                    if (Math.abs(err) < Math.abs(naive)) s[6]++;
                    int fd = Double.compare(f, anchor), ad = Double.compare(act, anchor);
                    if (fd != 0 && ad != 0) { s[4]++; if (fd == ad) s[5]++; }
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, double[]> en : acc.entrySet()) {
            double[] s = en.getValue();
            String[] kp = en.getKey().split("\\|");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("agent", kp[0]);
            r.put("horizon", kp[1]);
            r.put("n", (int) s[0]);
            r.put("avgAbsErrorPct", round2d(s[1] / s[0]));
            r.put("naiveAvgAbsErrorPct", round2d(s[2] / s[0]));
            r.put("biasPct", round2d(s[3] / s[0]));
            r.put("closerThanNaivePct", round2d(100.0 * s[6] / s[0]));
            r.put("directionCalls", (int) s[4]);
            r.put("directionHitPct", s[4] > 0 ? round2d(100.0 * s[5] / s[4]) : null);
            out.add(r);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", out);
        result.put("howToRead", "Error is forecast vs the realized daily close. An agent adds value only if its error is below the naive error (forecast = price at run time) and direction hits sit well above 50%. Bias above 0 means forecasts run too high. Need dozens of samples per row before trusting anything.");
        return result;
    }

    // ---------------------------------------------------------------- agent track-record task

    static final int TRACK_MIN_N = 10;

    /** Plain-text task for the agents: their own scored history, and rules for acting on it only when the sample is big enough. */
    @SuppressWarnings("unchecked")
    static String trackRecordText(Map<String, Object> stats) {
        List<Map<String, Object>> rows = stats == null ? List.of() : (List<Map<String, Object>>) stats.getOrDefault("rows", List.of());
        StringBuilder sb = new StringBuilder(" TRACK RECORD TASK (do this first): the Stooges' past forecasts have been scored against real daily closes. ");
        if (rows.isEmpty()) {
            sb.append("No forecast has finished yet, so there is nothing to learn from. Do not change your method. In wave2VerificationNote end with 'Track record: none yet.'");
            return sb.toString();
        }
        sb.append("Find the rows for YOUR agent name (Consensus is the blend). Columns: n finished forecasts | your avg error % | error % of the naive forecast 'price stays at the run-time price' | bias % (above 0 = you run too high) | direction hit % over n direction calls. ");
        List<Map<String, Object>> sorted = new ArrayList<>(rows);
        sorted.sort((a, b) -> {
            int c = String.valueOf(a.get("agent")).compareTo(String.valueOf(b.get("agent")));
            return c != 0 ? c : Integer.compare(horizonRank(String.valueOf(a.get("horizon"))), horizonRank(String.valueOf(b.get("horizon"))));
        });
        for (Map<String, Object> r : sorted) {
            sb.append("[").append(r.get("agent")).append(" ").append(r.get("horizon")).append(": n=").append(r.get("n"))
              .append(" | err ").append(r.get("avgAbsErrorPct")).append("% | naive ").append(r.get("naiveAvgAbsErrorPct"))
              .append("% | bias ").append(r.get("biasPct")).append("% | dir ").append(r.get("directionHitPct") == null ? "n/a" : r.get("directionHitPct") + "%")
              .append(" of ").append(r.get("directionCalls")).append("] ");
        }
        sb.append("RULES: (1) A row with n below ").append(TRACK_MIN_N).append(" proves nothing: do not change that horizon because of it. ")
          .append("(2) With n of ").append(TRACK_MIN_N).append(" or more: if your error is above the naive error, pull that horizon closer to the current price; if your bias is beyond 1.5% in one direction, correct for it by about that amount; if your direction hit rate is not clearly above 50%, keep that horizon near flat. ")
          .append("(3) This is for calibrating YOURSELF only. Never copy another agent's numbers or move toward the Consensus because of this table. ")
          .append("(4) End wave2VerificationNote with one short clause: 'Track record: ' followed by what you changed, or 'no change, n too small'.");
        return sb.toString();
    }

    private static int horizonRank(String h) { Integer d = HORIZON_DAYS.get(h); return d == null ? 9999 : d; }

    private volatile String trackCache = null;
    private volatile long trackCacheAt = 0;

    /** Cached for 10 minutes because scoring the history calls Yahoo. Never throws: a failure just means no track record this run. */
    private String trackRecord() {
        long now = System.currentTimeMillis();
        String c = trackCache;
        if (c != null && now - trackCacheAt < 10L * 60 * 1000) return c;
        try {
            c = trackRecordText(accuracyStats(history()));
        } catch (Exception e) {
            c = " TRACK RECORD TASK: unavailable this run (history could not be scored). Do not change your method. End wave2VerificationNote with 'Track record: unavailable.'";
        }
        trackCache = c; trackCacheAt = now;
        return c;
    }

    // ---------------------------------------------------------------- decision scorecard

    /** Every logged Decide verdict, the entry price and the latest price, so accuracy can be judged over weeks. JSON only; no UI change. */
    @GetMapping("/scorecard")
    public Map<String, Object> scorecard() {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Double> px = new java.util.HashMap<>();
        Pattern tp = Pattern.compile("^([A-Z0-9.\\-^]+)\\s*\\(");
        int directional = 0, hits = 0, noTrade = 0;
        double sumAbsNoTrade = 0;
        for (Map<String, Object> e : loadHistory()) {
            if (!"DECIDE".equals(String.valueOf(e.get("tab")))) continue;
            Matcher m = tp.matcher(String.valueOf(e.get("ticker")));
            if (!m.find()) continue;
            String und = m.group(1);
            double entry;
            Instant ts;
            try {
                entry = Double.parseDouble(String.valueOf(e.get("anchorPrice")));
                ts = Instant.parse(String.valueOf(e.get("timestamp")));
            } catch (Exception ex) { continue; }
            if (entry <= 0) continue;
            double now = px.computeIfAbsent(und, s -> {
                try { return fetchLiveQuote(s, false).price().doubleValue(); } catch (Exception ex) { return 0.0; }
            });
            if (now <= 0) continue;
            double ageH = java.time.Duration.between(ts, Instant.now()).toMinutes() / 60.0;
            double move = (now / entry - 1.0) * 100.0;
            String verdict = String.valueOf(e.get("verdict"));
            boolean done = ageH >= 36;
            Boolean hit = null;
            if ("LONG".equals(verdict)) hit = move > 0;
            else if ("SHORT".equals(verdict)) hit = move < 0;
            if (done) {
                if (hit != null) { directional++; if (hit) hits++; }
                else if ("NO_TRADE".equals(verdict)) { noTrade++; sumAbsNoTrade += Math.abs(move); }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("timestamp", e.get("timestamp"));
            row.put("ticker", e.get("ticker"));
            row.put("verdict", verdict);
            row.put("sizeHint", e.get("sizeHint"));
            row.put("entryPrice", round2(entry));
            row.put("latestPrice", round2(now));
            row.put("underlyingMovePct", round2(move));
            row.put("ageHours", round2(ageH));
            row.put("windowComplete", done);
            row.put("directionalHit", hit);
            rows.add(row);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("scoredDirectionalCalls", directional);
        summary.put("directionalHits", hits);
        summary.put("hitRatePct", directional > 0 ? round2(100.0 * hits / directional) : null);
        summary.put("scoredNoTradeCalls", noTrade);
        summary.put("avgAbsMoveOnNoTradePct", noTrade > 0 ? round2(sumAbsNoTrade / noTrade) : null);
        summary.put("note", "Scored only after 36 hours, against the latest price rather than the exact Tuesday close. Entry prices logged when the market was closed are stale. A few calls prove nothing; judge after dozens of directional calls.");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("decisions", rows);
        return out;
    }

    private static final String PUT_CALL_NOTE =
        "Put/call below 1 means MORE call than put open interest (call-heavy); above 1 means put-heavy. It describes option positioning, not a forecast, "
        + "and call-heavy is NOT 'defensive hedging'. Expiries less than 3 days out are excluded from the front-expiry figure.";

    private static double leadingNumber(String text) {
        if (text == null) return Double.NaN;
        Matcher m = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(text);
        return m.find() ? Double.parseDouble(m.group(1)) : Double.NaN;
    }

    /** Code-computed price facts for any ticker, plus Deribit/alternative.me derivatives for crypto. Agents must quote these, not search for them. */
    private String buildLiveFactsDirective(String sym) {
        boolean crypto = sym.endsWith("-USD");
        double dpy = crypto ? 365.0 : 252.0;
        List<Double> closes = fetchDailyCloses(sym);
        StringBuilder sb = new StringBuilder();
        sb.append(" LIVE PRICE FACT SHEET (code-computed from daily closes; authoritative; quote these returns and moving averages, do not search for them or state different ones): ")
          .append(DecisionLogic.priceAction(closes, dpy)).append(". ").append(DecisionLogic.maSummary(closes)).append(".");
        Map<String, String> rates = fetchRatesFacts();
        sb.append(" LIVE RATES FACT SHEET (code-fetched; authoritative): US 10-year yield = ").append(rates.get("US10Y"))
          .append("; 13-week bill yield = ").append(rates.get("US13WeekBill")).append("; dollar index = ").append(rates.get("DollarIndex"))
          .append(". Quote yields only from here. Any Fed funds rate, dot plot or inflation figure not in this directive must be labelled unverified.");
        if (crypto) {
            Map<String, String> d = fetchDerivFacts(sym);
            sb.append(" LIVE DERIVATIVES FACT SHEET (code-fetched from Deribit and alternative.me; authoritative; quote only these numbers with their venue label; UNAVAILABLE means write 'no data'): ")
              .append("perp funding = ").append(d.get("funding")).append("; perp open interest = ").append(d.get("oi"))
              .append("; options put/call OI all expiries = ").append(d.get("putCallAll")).append("; front expiry = ").append(d.get("putCallFront"))
              .append("; DVOL = ").append(d.get("dvol")).append(" (DVOL is market implied volatility); Fear and Greed = ").append(d.get("fng"))
              .append(". ").append(PUT_CALL_NOTE);
        } else {
            Map<String, String> eo = null;
            try { eo = fetchEquityOptionsFacts(sym, fetchLiveQuote(sym, false).price().doubleValue()); } catch (Exception ignored) {}
            if (eo != null) {
                sb.append(" LIVE OPTIONS FACT SHEET (Yahoo options chain, code-fetched, ONE expiry only, delayed; authoritative for put/call; there is NO gamma or dealer-positioning data): expiry = ")
                  .append(eo.get("expiry")).append("; put/call open interest = ").append(eo.get("putCallOI"))
                  .append("; put/call volume = ").append(eo.get("putCallVol")).append("; at-the-money implied volatility = ").append(eo.get("atmIV"))
                  .append(". ").append(PUT_CALL_NOTE)
                  .append(" Any other options, gamma or open-interest figure found by web search must be labelled 'web-reported, unverified' and must not drive a direction call.");
            } else {
                sb.append(" NO code-fetched options data is available for this stock. Any put/call, open interest, gamma or dealer-positioning figure found by web search must be labelled 'web-reported, unverified' and must not drive a direction call.");
            }
        }
        return sb.toString();
    }

    private double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    @PostMapping("/predict-etf")
    @SuppressWarnings("unchecked")
    public Map<String, Object> predictEtf(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(defaultValue = "10000") BigDecimal trancheSize,
            @RequestParam(required = false) BigDecimal avgCostOverride) {

        String etfSym = etf.trim().toUpperCase();
        String undSym = underlying.trim().toUpperCase();

        QuoteResult etfQuote = fetchLiveQuote(etfSym, true);
        QuoteResult undQuote = fetchLiveQuote(undSym, true);
        BigDecimal etfPrice = etfQuote.price();
        BigDecimal undPrice = undQuote.price();

        double leverage = 2.0;
        String dirLower = direction.toLowerCase();
        if (dirLower.contains("short")) {
            leverage = dirLower.contains("1x") ? -1.0 : -2.0;
        }

        String tab = "TACTICAL";
        String wave1Query = "ETH-USD".equals(undSym)
            ? "Ethereum ETH liquidation heatmap funding rate open interest Deribit max pain ETF flows Dec 2026"
            : undSym + " post-earnings drawdown 50 200 day moving average export controls ex-dividend Dec 2026";

        String ethFocus = "ETH-USD".equals(undSym)
            ? "For ETH-USD (crypto, NO corporate earnings/EPS/P/E): rely ONLY on derivatives, on-chain flows, perpetual funding rate, open interest, and options skew. Label Crypto Fear & Greed separately from VIX. Do NOT invent or repeat static support/resistance levels."
            : "";

        List<String> urls = props.getAgentUrls();

        List<Map<String, Object>> round1 = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> {
                Map<String, Object> r = restClient.post()
                    .uri(url + "/api/agent/round1")
                    .body(Map.of(
                        "ticker", undSym,
                        "tab", tab,
                        "currentPrice", undPrice,
                        "wave1Query", wave1Query,
                        "ethScenarioPrompt", ethFocus
                    ))
                    .retrieve()
                    .body(Map.class);
                if (r != null) recordUsageFromResponse(r);
                return r;
            }, executor))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        List<String> wave2Queries = round1.stream()
            .map(r -> r.get("wave2SuggestedQuery"))
            .filter(q -> q != null && !String.valueOf(q).isBlank())
            .map(String::valueOf)
            .toList();

        List<CompletableFuture<Map<String, Object>>> exFutures = new ArrayList<>();
        for (int i = 0; i < round1.size(); i++) {
            final int idx = i;
            Map<String, Object> asker = round1.get(idx);
            String question = String.valueOf(asker.getOrDefault("questionToCouncil", "")).trim();
            if (question.isEmpty()) continue;

            int targetIdx = (idx + 1) % urls.size();
            String targetUrl = urls.get(targetIdx);
            Map<String, Object> targetR1 = round1.get(targetIdx);

            exFutures.add(CompletableFuture.supplyAsync(() -> {
                Map<String, Object> reply = restClient.post()
                    .uri(targetUrl + "/api/agent/exchange")
                    .body(Map.of(
                        "ticker", undSym,
                        "tab", tab,
                        "currentPrice", undPrice,
                        "fromAgent", String.valueOf(asker.get("agentName")),
                        "question", question,
                        "myRound1", String.valueOf(targetR1.getOrDefault("round1Message", ""))
                    ))
                    .retrieve()
                    .body(Map.class);
                if (reply == null) return null;
                recordUsageFromResponse(reply);
                return Map.of(
                    "from", String.valueOf(asker.get("agentName")),
                    "to", String.valueOf(reply.get("agentName")),
                    "question", question,
                    "answer", String.valueOf(reply.get("answer"))
                );
            }, executor));
        }
        List<Map<String, Object>> dialogue = exFutures.stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        List<Map<String, Object>> forecasts = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> {
                Map<String, Object> f = restClient.post()
                    .uri(url + "/api/agent/finalize")
                    .body(Map.of(
                        "ticker", undSym,
                        "tab", tab,
                        "currentPrice", undPrice,
                        "wave2Queries", wave2Queries,
                        "ethScenarioPrompt", ethFocus
                    ))
                    .retrieve()
                    .body(Map.class);
                if (f != null) recordUsageFromResponse(f);
                return f;
            }, executor))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        List<String> horizons = List.of("1d", "7d", "30d");
        Map<String, BigDecimal> undConsensus = calculateConsensus(forecasts, horizons);
        Map<String, BigDecimal> etfConsensus = new LinkedHashMap<>();
        Map<String, BigDecimal> pnlConsensus = new LinkedHashMap<>();
        Map<String, BigDecimal> directionPnlConsensus = new LinkedHashMap<>();
        Map<String, BigDecimal> decayPnlConsensus = new LinkedHashMap<>();

        BigDecimal shares = etfPrice.compareTo(BigDecimal.ZERO) > 0
            ? trancheSize.divide(etfPrice, 0, RoundingMode.FLOOR)
            : BigDecimal.ZERO;

        double annualVol = ANNUAL_VOL_BY_ASSET.getOrDefault(undSym, undSym.endsWith("-USD") ? 0.60 : 0.50);
        for (Map.Entry<String, BigDecimal> entry : undConsensus.entrySet()) {
            if (undPrice.compareTo(BigDecimal.ZERO) <= 0) continue;
            String h = entry.getKey();
            BigDecimal avgUnd = entry.getValue();
            double pctMove = avgUnd.subtract(undPrice)
                .divide(undPrice, 6, RoundingMode.HALF_UP)
                .doubleValue();
            double days = "1d".equals(h) ? 1.0 : "7d".equals(h) ? 7.0 : 30.0;
            double tYears = days / 365.0;
            // Daily-reset volatility decay approx: -0.5 * |L| * (|L| - 1) * sigma^2 * T
            double absLev = Math.abs(leverage);
            double decayDrag = 0.5 * absLev * Math.max(0.0, absLev - 1.0) * annualVol * annualVol * tYears;
            double linearMult = Math.max(0.05, 1.0 + (leverage * pctMove));
            double etfMult = Math.max(0.05, linearMult - decayDrag);
            BigDecimal impliedEtf = etfPrice.multiply(BigDecimal.valueOf(etfMult))
                .setScale(2, RoundingMode.HALF_UP);
            etfConsensus.put(h, impliedEtf);

            BigDecimal pnl = impliedEtf.subtract(etfPrice).multiply(shares)
                .setScale(2, RoundingMode.HALF_UP);
            pnlConsensus.put(h, pnl);

            BigDecimal dirPnl = etfPrice.multiply(BigDecimal.valueOf(linearMult - 1.0)).multiply(shares)
                .setScale(2, RoundingMode.HALF_UP);
            BigDecimal decPnl = pnl.subtract(dirPnl).setScale(2, RoundingMode.HALF_UP);
            directionPnlConsensus.put(h, dirPnl);
            decayPnlConsensus.put(h, decPnl);
        }

        runCount.incrementAndGet();
        saveBudgetState();
        appendHistoryEntry(etfSym + "/" + undSym, tab, undPrice, undConsensus, forecasts);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("etf", etfSym);
        response.put("underlying", undSym);
        response.put("direction", direction);
        response.put("leverage", leverage);
        response.put("etfPrice", etfPrice);
        response.put("etfSource", etfQuote.source());
        response.put("undPrice", undPrice);
        response.put("undSource", undQuote.source());
        response.put("asOf", Instant.now().toString());
        response.put("trancheSize", trancheSize);
        response.put("estShares", shares);
        response.put("horizons", horizons);
        response.put("forecasts", forecasts);
        response.put("undConsensus", undConsensus);
        // IV-calibrated 30d 1-sigma move & approximate -20% stop breach probability
        double sigma30 = annualVol * Math.sqrt(30.0 / 365.0);
        double stopThresholdUnd = -0.20 / Math.abs(leverage); // e.g., -10% on 2x Long
        double zScore = (stopThresholdUnd - 0.0) / sigma30;
        double stopBreachProbPct = Math.round(normalCdf(zScore) * 1000.0) / 10.0;

        BigDecimal heldQty = HELD_SHARES.getOrDefault(etfSym, BigDecimal.ZERO);
        Map<String, BigDecimal> heldPnlConsensus = new LinkedHashMap<>();
        if (heldQty.compareTo(BigDecimal.ZERO) > 0) {
            for (Map.Entry<String, BigDecimal> entry : etfConsensus.entrySet()) {
                BigDecimal hp = entry.getValue().subtract(etfPrice).multiply(heldQty)
                    .setScale(2, RoundingMode.HALF_UP);
                heldPnlConsensus.put(entry.getKey(), hp);
            }
        }
        Map<String, Map<String, Object>> rolling5 = computeRollingMedianStats(etfSym + "/" + undSym, tab, horizons, 5);

        response.put("undConsensusStats", calculateConsensusStats(forecasts, horizons, undPrice, tab));
        List<String> predFlags = new ArrayList<>(validateForecasts(forecasts, horizons, undPrice));
        predFlags.addAll(optionsClaimFlags(forecasts, undSym));
        response.put("validationFlags", predFlags);
        response.put("rollingMedian5", rolling5);
        response.put("etfConsensus", etfConsensus);
        response.put("pnlConsensus", pnlConsensus);
        response.put("directionPnlConsensus", directionPnlConsensus);
        response.put("decayPnlConsensus", decayPnlConsensus);
        response.put("heldShares", heldQty);
        BigDecimal avgCost = (avgCostOverride != null && avgCostOverride.compareTo(BigDecimal.ZERO) > 0) ? avgCostOverride : HELD_AVG_COST.getOrDefault(etfSym, etfPrice);
        BigDecimal costBasis = avgCost.multiply(heldQty).setScale(2, RoundingMode.HALF_UP);
        BigDecimal heldVal = etfPrice.multiply(heldQty).setScale(2, RoundingMode.HALF_UP);
        boolean hasExplicitCost = (avgCostOverride != null && avgCostOverride.compareTo(BigDecimal.ZERO) > 0);
        response.put("heldAvgCost", avgCost);
        response.put("heldCostIsLiveFallback", !hasExplicitCost);
        response.put("heldCostBasis", costBasis);
        response.put("heldUnrealizedPnl", heldVal.subtract(costBasis).setScale(2, RoundingMode.HALF_UP));
        response.put("heldValue", heldVal);
        response.put("heldPnlConsensus", heldPnlConsensus);
        if ("ETH-USD".equals(undSym)) {
            response.put("tripwire", "ETH $1,600–$1,650 | User ETHD stop at ETH $1,600 (~-5.7% on ETHD) vs panel -20% ETF stop ($40.26 / ETH ~$1,715)");
        }
        response.put("assumedAnnualVol", annualVol);
        response.put("iv30dOneSigmaPct", round2(sigma30 * 100.0));
        response.put("stopBreachProb30dPct", stopBreachProbPct);
        response.put("dialogue", dialogue);
        response.put("stop20Price", etfPrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP));
        response.put("trim35Price", etfPrice.multiply(new BigDecimal("1.35")).setScale(2, RoundingMode.HALF_UP));
        response.put("trim50Price", etfPrice.multiply(new BigDecimal("1.50")).setScale(2, RoundingMode.HALF_UP));
        response.put("budget", buildBudgetSnapshot());
        return response;
    }

    @PostMapping("/run")
    @SuppressWarnings("unchecked")
    public Map<String, Object> run(
            @RequestParam String ticker,
            @RequestParam String tab,
            @RequestParam(required = false, defaultValue = "6mo") String focusHorizon,
            @RequestParam(required = false, defaultValue = "5") int samples) {
        final int sampleN = clampSamples(samples);

        String sym = ticker.trim().toUpperCase();
        if (props.isStrictUniverseOnly() && !fullUniverse().contains(sym)) {
            return Map.of("error", "Ticker not in strict Stooges universe: " + sym);
        }

        QuoteResult quote = fetchLiveQuote(sym, true);
        BigDecimal anchorPrice = quote.price();
        if (anchorPrice == null || anchorPrice.signum() <= 0) {
            return Map.of("error", "No live quote available for " + sym);
        }

        Map<String, BigDecimal> benchmarks = new LinkedHashMap<>();
        benchmarks.put("VIX", fetchLiveQuote("^VIX", false).price());
        benchmarks.put("SPX", fetchLiveQuote("^GSPC", false).price());
        benchmarks.put("QQQ", fetchLiveQuote("QQQ", false).price());

        String wave1Query = ("ETH-USD".equals(sym) && "TACTICAL".equals(tab))
            ? "Ethereum ETH liquidation heatmap funding rate open interest Deribit max pain ETF flows Dec 2026"
            : ("LONG_TERM".equals(tab)
                ? sym + " FY2027 FY2028 earnings guidance revenue gross margin buybacks Dec 2026"
                : sym + " latest price action options flow gamma wall short term momentum Dec 2026");

        String ethFocus = ("ETH-USD".equals(sym) && "TACTICAL".equals(tab))
            ? "Instead of giving only a single point price, evaluate 24h-7d probability odds (%) for: "
              + "1) Squeeze Up (>$1,550 toward $1,600 ETHD stop), "
              + "2) Chop ($1,475-$1,550), and "
              + "3) Flush Down (<$1,475 toward $1,376.92 DCA bid). "
              + "Cite liquidation imbalance, funding rate, and Deribit options max pain in wave2VerificationNote."
            : "";

        List<String> urls = props.getAgentUrls();

        List<Map<String, Object>> round1 = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> {
                Map<String, Object> r = restClient.post()
                    .uri(url + "/api/agent/round1")
                    .body(Map.of(
                        "ticker", sym,
                        "tab", tab,
                        "currentPrice", anchorPrice,
                        "wave1Query", wave1Query,
                        "ethScenarioPrompt", ethFocus
                    ))
                    .retrieve()
                    .body(Map.class);
                if (r != null) recordUsageFromResponse(r);
                return r;
            }, executor))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        List<String> wave2Queries = round1.stream()
            .map(r -> r.get("wave2SuggestedQuery"))
            .filter(q -> q != null && !String.valueOf(q).isBlank())
            .map(String::valueOf)
            .toList();

        List<CompletableFuture<Map<String, Object>>> exFutures = new ArrayList<>();
        for (int i = 0; i < round1.size(); i++) {
            final int idx = i;
            Map<String, Object> asker = round1.get(idx);
            String question = String.valueOf(asker.getOrDefault("questionToCouncil", "")).trim();
            if (question.isEmpty()) continue;

            int targetIdx = (idx + 1) % urls.size();
            String targetUrl = urls.get(targetIdx);
            Map<String, Object> targetR1 = round1.get(targetIdx);

            exFutures.add(CompletableFuture.supplyAsync(() -> {
                Map<String, Object> reply = restClient.post()
                    .uri(targetUrl + "/api/agent/exchange")
                    .body(Map.of(
                        "ticker", sym,
                        "tab", tab,
                        "currentPrice", anchorPrice,
                        "fromAgent", String.valueOf(asker.get("agentName")),
                        "question", question,
                        "myRound1", String.valueOf(targetR1.getOrDefault("round1Message", ""))
                    ))
                    .retrieve()
                    .body(Map.class);
                if (reply == null) return null;
                recordUsageFromResponse(reply);
                return Map.of(
                    "from", String.valueOf(asker.get("agentName")),
                    "to", String.valueOf(reply.get("agentName")),
                    "question", question,
                    "answer", String.valueOf(reply.get("answer"))
                );
            }, executor));
        }
        List<Map<String, Object>> dialogue = exFutures.stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        List<String> horizons = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");

        List<Map<String, Object>> forecasts = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> finalizeSampled(url, Map.of(
                        "ticker", sym,
                        "tab", tab,
                        "currentPrice", anchorPrice,
                        "wave2Queries", wave2Queries,
                        "ethScenarioPrompt", ethFocus
                    ), horizons, anchorPrice, sampleN), executor))
            .toList()
            .stream()
            .map(CompletableFuture::join)
            .filter(Objects::nonNull)
            .toList();

        Map<String, BigDecimal> consensus = calculateConsensus(forecasts, horizons);
        runCount.incrementAndGet();
        saveBudgetState();
        appendHistoryEntry(sym, tab, anchorPrice, consensus, forecasts);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ticker", sym);
        response.put("tab", tab);
        response.put("focusHorizon", focusHorizon);
        response.put("anchorPrice", anchorPrice);
        response.put("quoteSource", quote.source());
        response.put("asOf", quote.asOf().toString());
        response.put("benchmarks", benchmarks);
        response.put("horizons", horizons);
        response.put("round1", round1);
        response.put("dialogue", dialogue);
        response.put("forecasts", forecasts);
        response.put("consensus", consensus);
        response.put("consensusStats", calculateConsensusStats(forecasts, horizons, anchorPrice, tab));
        response.put("budget", buildBudgetSnapshot());
        return response;
    }

    @SuppressWarnings("unchecked")
    private synchronized List<Map<String, Object>> loadHistory() {
        try {
            if (Files.exists(HISTORY_FILE)) {
                return mapper.readValue(HISTORY_FILE.toFile(), List.class);
            }
        } catch (Exception e) {
            System.err.println("Could not load " + HISTORY_FILE + ": " + e.getMessage());
        }
        return new ArrayList<>();
    }

    private void appendHistoryEntry(String ticker, String tab, BigDecimal anchorPrice,
                                    Map<String, BigDecimal> consensus, List<Map<String, Object>> forecasts) {
        appendHistoryEntry(ticker, tab, anchorPrice, consensus, forecasts, null);
    }

    private synchronized void appendHistoryEntry(
            String ticker,
            String tab,
            BigDecimal anchorPrice,
            Map<String, BigDecimal> consensus,
            List<Map<String, Object>> forecasts,
            Map<String, Object> sessionForecast) {
        // A run with no forecast numbers at all (agents down mid-run) is noise: don't save it.
        boolean noSession = sessionForecast == null || ((Map<?, ?>) sessionForecast.getOrDefault("consensus", Map.of())).isEmpty();
        if ((consensus == null || consensus.isEmpty()) && noSession
                && ("TACTICAL".equals(tab) || "LONG_TERM".equals(tab))) {
            return;
        }
        try {
            List<Map<String, Object>> list = new ArrayList<>(loadHistory());
            Map<String, Object> agentTargets = new LinkedHashMap<>();
            Map<String, Object> agentSpread = new LinkedHashMap<>();
            for (Map<String, Object> f : forecasts) {
                Object name = f.get("agentName");
                Object prices = f.get("pricesByTimeframe");
                if (name != null && prices != null) {
                    agentTargets.put(String.valueOf(name), prices);
                    if (f.get("sampleSpread") != null) {
                        Map<String, Object> sp = new LinkedHashMap<>();
                        sp.put("samples", f.get("samples"));
                        sp.put("byHorizon", f.get("sampleSpread"));
                        agentSpread.put(String.valueOf(name), sp);
                    }
                }
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("ticker", ticker);
            entry.put("tab", tab);
            entry.put("anchorPrice", anchorPrice);
            entry.put("consensus", consensus);
            entry.put("agentTargets", agentTargets);
            if (!agentSpread.isEmpty()) entry.put("agentSpread", agentSpread);
            if (sessionForecast != null) entry.put("sessionForecast", sessionForecast);
            list.add(entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(HISTORY_FILE.toFile(), list);
        } catch (Exception e) {
            System.err.println("Could not save " + HISTORY_FILE + ": " + e.getMessage());
        }
    }

    private synchronized void appendGutCheckHistory(
            String etf,
            String und,
            BigDecimal etfPrice,
            BigDecimal undPrice,
            String consensusVerdict,
            String impulse,
            String limitPrice,
            List<Map<String, Object>> checks) {
        try {
            List<Map<String, Object>> list = new ArrayList<>(loadHistory());
            Map<String, Object> verdicts = new LinkedHashMap<>();
            for (Map<String, Object> c : checks) {
                verdicts.put(String.valueOf(c.get("agentName")), c.get("verdict"));
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("ticker", etf + "/" + und);
            entry.put("etf", etf);
            entry.put("tab", "GUT_CHECK");
            entry.put("anchorPrice", etfPrice);
            entry.put("undPrice", undPrice);
            entry.put("verdict", consensusVerdict);
            entry.put("impulse", impulse);
            entry.put("limitPrice", limitPrice);
            entry.put("consensus", Map.of("verdict", consensusVerdict));
            entry.put("agentTargets", verdicts);
            list.add(entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(HISTORY_FILE.toFile(), list);
        } catch (Exception e) {
            System.err.println("Could not save gut-check to " + HISTORY_FILE + ": " + e.getMessage());
        }
    }

    private void recordUsageFromResponse(Map<String, Object> agentResponse) {
        if (agentResponse == null || !(agentResponse.get("usage") instanceof Map<?, ?> usage)) {
            return;
        }
        long prompt = parseLong(usage.get("promptTokens"));
        long output = parseLong(usage.get("outputTokens"));
        long total = parseLong(usage.get("totalTokens"));
        if (total == 0 && (prompt > 0 || output > 0)) {
            total = prompt + output;
        }
        if (total == 0) return;

        // Hidden "thinking" and tool tokens are in totalTokens but not in prompt or output; Google bills them at the output rate.
        long hidden = Math.max(0L, total - prompt - output);
        BigDecimal inputCost = BigDecimal.valueOf(prompt)
            .multiply(inputRatePer1M)
            .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(output + hidden)
            .multiply(outputRatePer1M)
            .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        BigDecimal callCost = inputCost.add(outputCost);

        totalTokens.addAndGet(total);
        spentUsd.updateAndGet(prev -> prev.add(callCost));
    }

    private long parseLong(Object val) {
        if (val == null) return 0L;
        try {
            return Long.parseLong(String.valueOf(val));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private synchronized void loadBudgetState() {
        try {
            if (Files.exists(BUDGET_FILE)) {
                Map<?, ?> state = mapper.readValue(BUDGET_FILE.toFile(), Map.class);
                if (state.get("runsCompleted") != null) {
                    runCount.set(Integer.parseInt(String.valueOf(state.get("runsCompleted"))));
                }
                if (state.get("totalTokens") != null) {
                    totalTokens.set(Long.parseLong(String.valueOf(state.get("totalTokens"))));
                }
                if (state.get("spent") != null) {
                    spentUsd.set(new BigDecimal(String.valueOf(state.get("spent"))));
                }
            } else {
                spentUsd.set(new BigDecimal("0.470000"));
                saveBudgetState();
            }
        } catch (Exception e) {
            System.err.println("Could not load " + BUDGET_FILE + ": " + e.getMessage());
        }
    }

    private synchronized void saveBudgetState() {
        try {
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("startingBudget", props.getBudget().getStartingBudget().setScale(2, RoundingMode.HALF_UP));
            state.put("runsCompleted", runCount.get());
            state.put("totalTokens", totalTokens.get());
            state.put("spent", spentUsd.get().setScale(6, RoundingMode.HALF_UP));
            mapper.writerWithDefaultPrettyPrinter().writeValue(BUDGET_FILE.toFile(), state);
        } catch (Exception e) {
            System.err.println("Could not save " + BUDGET_FILE + ": " + e.getMessage());
        }
    }

    /** The latest trading day's real open, mid-day and close for one symbol (all three listed; future ones pending), with the agents' predictions from the latest Tactical run for that day. */
    @GetMapping("/tape")
    public Map<String, Object> tape(@RequestParam String ticker, @RequestParam(defaultValue = "0") double anchor) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slots", List.of());
        String sym = ticker == null ? "" : ticker.trim().toUpperCase();
        if (sym.isEmpty() || !fullUniverse().contains(sym)) return out;
        boolean crypto = sym.endsWith("-USD");
        java.time.ZoneId z = crypto ? java.time.ZoneOffset.UTC : java.time.ZoneId.of("America/New_York");
        long nowSec = java.time.Instant.now().getEpochSecond();
        java.time.LocalDate today = Instant.ofEpochSecond(nowSec).atZone(z).toLocalDate();
        java.time.LocalDate d = today;
        if (!crypto) {
            // before today's open, or on a weekend, show the last trading day instead
            while (isWeekend(d) || (d.equals(today) && slotTimes(d, false, z)[0] > nowSec)) d = d.minusDays(1);
        }
        java.util.TreeMap<Long, Double> bars = intradaySeries(sym);
        long[] times = slotTimes(d, crypto, z);

        // latest Tactical run for this symbol that made a session forecast for this day
        Map<?, ?> sf = null;
        double runAnchor = 0;
        List<Map<String, Object>> hist = loadHistory();
        for (int i = hist.size() - 1; i >= 0; i--) {
            Map<String, Object> h = hist.get(i);
            if ("TACTICAL".equals(String.valueOf(h.get("tab"))) && sym.equals(String.valueOf(h.get("ticker")))
                    && h.get("sessionForecast") instanceof Map<?, ?> m && d.toString().equals(String.valueOf(m.get("date")))) {
                sf = m;
                try { runAnchor = Double.parseDouble(String.valueOf(h.get("anchorPrice"))); } catch (Exception ignored) {}
                break;
            }
        }
        double ref = anchor > 0 ? anchor : runAnchor;
        Map<String, Map<String, Object>> cmp = new LinkedHashMap<>();
        for (Map<String, Object> m : sessionCompare(sf, bars, z, ref, nowSec)) cmp.put(String.valueOf(m.get("label")), m);

        List<Map<String, Object>> slots = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", SESSION_LABELS[i]);
            m.put("clock", slotClock(i, crypto));
            Double px = slotActual(bars, i, times[i], nowSec);
            if (px != null) {
                m.put("price", round2d(px));
                if (ref > 0) m.put("movePct", round2d((px / ref - 1.0) * 100.0));
            } else {
                m.put("pending", true);
            }
            Map<String, Object> c = cmp.get(SESSION_LABELS[i]);
            if (c != null) {
                m.put("predicted", c.get("predicted"));
                if (c.get("agents") != null) m.put("agents", c.get("agents"));
                if (c.get("errPct") != null) m.put("errPct", c.get("errPct"));
                if (c.get("beatStay") != null) m.put("beatStay", c.get("beatStay"));
            }
            slots.add(m);
        }
        out.put("date", d.toString());
        out.put("hasForecast", !cmp.isEmpty());
        out.put("slots", slots);
        return out;
    }

    @GetMapping("/budget")
    public Map<String, Object> budget() {
        return buildBudgetSnapshot();
    }

    /** Calibrate to Google's real bill: set the running total to the figure shown in Google Cloud Billing, then keep adding each run. */
    @PostMapping("/budget/sync")
    public Map<String, Object> syncBudget(@RequestParam String spent) {
        BigDecimal v;
        try { v = new BigDecimal(spent.replace("$", "").trim()); } catch (NumberFormatException e) { return Map.of("error", "not a number: " + spent); }
        if (v.signum() < 0 || v.compareTo(new BigDecimal("100000")) > 0) return Map.of("error", "out of range");
        spentUsd.set(v);
        saveBudgetState();
        return buildBudgetSnapshot();
    }

    private Map<String, Object> buildBudgetSnapshot() {
        int runs = runCount.get();
        long tokens = totalTokens.get();
        BigDecimal starting = props.getBudget().getStartingBudget().setScale(2, RoundingMode.HALF_UP);
        BigDecimal spent = spentUsd.get().setScale(4, RoundingMode.HALF_UP);
        BigDecimal remaining = starting.subtract(spent).max(BigDecimal.ZERO).setScale(4, RoundingMode.HALF_UP);

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("startingBudget", starting);
        b.put("runsCompleted", runs);
        b.put("totalTokens", tokens);
        b.put("spent", spent);
        b.put("remaining", remaining);
        return b;
    }

    private List<String> validateForecasts(List<Map<String, Object>> forecasts, List<String> horizons, BigDecimal anchorPrice) {
        List<String> flags = new ArrayList<>();
        for (Map<String, Object> f : forecasts) {
            String agent = String.valueOf(f.getOrDefault("agentName", "Unknown"));
            Object mapObj = f.get("pricesByTimeframe");
            if (!(mapObj instanceof Map<?, ?> prices)) {
                flags.add(agent + ": missing pricesByTimeframe");
                continue;
            }
            for (String h : horizons) {
                Object raw = prices.get(h);
                if (raw == null) {
                    raw = switch (h) { case "7d" -> prices.get("1wk"); case "30d" -> prices.get("1mo"); default -> null; };
                }
                if (raw != null && lookupHorizonPrice(prices, h) == null) {
                    flags.add(agent + ": " + h + " forecast " + raw + " is not a valid price and was excluded from the consensus");
                }
            }
            List<BigDecimal> vals = new ArrayList<>();
            for (String h : horizons) {
                Object v = lookupHorizonPrice(prices, h);
                if (v != null) {
                    try { vals.add(new BigDecimal(String.valueOf(v))); } catch (NumberFormatException ignored) {}
                }
            }
            if (vals.size() < horizons.size()) {
                flags.add(agent + ": partial horizons (" + vals.size() + "/" + horizons.size() + ")");
            }
            // Flag mechanical straight-line extrapolation across 3+ horizons
            if (vals.size() >= 3) {
                BigDecimal step0 = vals.get(1).subtract(vals.get(0)).abs();
                boolean allEqual = true;
                for (int i = 2; i < vals.size(); i++) {
                    BigDecimal stepI = vals.get(i).subtract(vals.get(i - 1)).abs();
                    if (stepI.subtract(step0).abs().compareTo(new BigDecimal("1.00")) > 0) {
                        allEqual = false;
                        break;
                    }
                }
                if (allEqual && step0.compareTo(BigDecimal.ZERO) > 0) {
                    flags.add(agent + ": straight-line step extrapolation detected");
                }
            }
            // Direction call vs numeric forecast vs own invalidation level
            Map<String, BigDecimal> numericForecasts = new LinkedHashMap<>();
            for (String h : horizons) {
                Object v = lookupHorizonPrice(prices, h);
                if (v != null) {
                    try { numericForecasts.put(h, new BigDecimal(String.valueOf(v))); } catch (NumberFormatException ignored) {}
                }
            }
            flags.addAll(DecisionLogic.invalidationConflicts(agent, String.valueOf(f.getOrDefault("rationale", "")), numericForecasts));
            if (f.get("directionCall") instanceof Map<?, ?> dc && anchorPrice != null) {
                for (Map.Entry<String, BigDecimal> e : numericForecasts.entrySet()) {
                    Object callObj = dc.get(e.getKey());
                    if (callObj == null) continue;
                    String call = String.valueOf(callObj).trim().toUpperCase();
                    int cmp = e.getValue().compareTo(anchorPrice);
                    if ("UP".equals(call) && cmp < 0) {
                        flags.add(agent + ": " + e.getKey() + " says UP but forecast $" + e.getValue() + " is below anchor $" + anchorPrice);
                    } else if ("DOWN".equals(call) && cmp > 0) {
                        flags.add(agent + ": " + e.getKey() + " says DOWN but forecast $" + e.getValue() + " is above anchor $" + anchorPrice);
                    }
                }
            }
            String rationale = String.valueOf(f.getOrDefault("rationale", "")).toLowerCase();
            if (rationale.contains("bear/base/url")) {
                flags.add(agent + ": typo 'Bear/Base/Url' detected");
            }
            if (rationale.contains("annualized") && (rationale.contains("$42") || rationale.contains("$43.5"))) {
                flags.add(agent + ": possible quarterly-as-annual EPS leak");
            }
            // Programmatically verify forecasts fall within stated Bear–Bull range
            Matcher rangeMatcher = Pattern.compile("bear[^$0-9]{0,20}\\$?([0-9,]+(?:\\.[0-9]+)?).{0,60}?bull[^$0-9]{0,20}\\$?([0-9,]+(?:\\.[0-9]+)?)", Pattern.CASE_INSENSITIVE).matcher(rationale);
            if (rangeMatcher.find()) {
                try {
                    BigDecimal bear = new BigDecimal(rangeMatcher.group(1).replace(",", ""));
                    BigDecimal bull = new BigDecimal(rangeMatcher.group(2).replace(",", ""));
                    if (bear.compareTo(bull) < 0) {
                        for (String h : horizons) {
                            Object v = lookupHorizonPrice(prices, h);
                            if (v != null) {
                                BigDecimal fv = new BigDecimal(String.valueOf(v));
                                if (fv.compareTo(bear) < 0 || fv.compareTo(bull) > 0) {
                                    flags.add(agent + ": " + h + " forecast ($" + fv + ") outside stated Bear–Bull ($" + bear + "–$" + bull + ")");
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        for (String h : horizons) {
            List<BigDecimal> hVals = new ArrayList<>();
            for (Map<String, Object> f : forecasts) {
                if (f.get("pricesByTimeframe") instanceof Map<?, ?> p) {
                    Object v = lookupHorizonPrice(p, h);
                    if (v != null) {
                        try { hVals.add(new BigDecimal(String.valueOf(v))); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (hVals.size() >= 2 && hVals.stream().distinct().count() < hVals.size()) {
                flags.add("Horizon " + h + ": identical forecast values across agents (possible anchoring/copying)");
            }
        }
        return flags;
    }

    private Map<String, Map<String, Object>> computeRollingMedianStats(String ticker, String tab, List<String> horizons, int maxRuns) {
        List<Map<String, Object>> matching = new ArrayList<>();
        List<Map<String, Object>> all = loadHistory();
        for (int i = all.size() - 1; i >= 0 && matching.size() < maxRuns; i--) {
            Map<String, Object> entry = all.get(i);
            String t = String.valueOf(entry.getOrDefault("ticker", ""));
            String tb = String.valueOf(entry.getOrDefault("tab", ""));
            if (ticker.equalsIgnoreCase(t) && tab.equalsIgnoreCase(tb)) {
                matching.add(entry);
            }
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (matching.isEmpty()) return out;
        for (String h : horizons) {
            List<BigDecimal> vals = new ArrayList<>();
            for (Map<String, Object> entry : matching) {
                Object cObj = entry.get("consensus");
                if (cObj instanceof Map<?, ?> cMap) {
                    Object v = cMap.get(h);
                    if (v != null) {
                        try { vals.add(new BigDecimal(String.valueOf(v))); } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (!vals.isEmpty()) {
                vals.sort(BigDecimal::compareTo);
                int n = vals.size();
                BigDecimal median = (n % 2 == 1)
                    ? vals.get(n / 2)
                    : vals.get(n / 2 - 1).add(vals.get(n / 2)).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("runs", n);
                row.put("median", median);
                if (n >= 5) {
                    BigDecimal q25 = vals.get(Math.max(0, (n - 1) / 4));
                    BigDecimal q75 = vals.get(Math.min(n - 1, (3 * (n - 1)) / 4));
                    row.put("q25", q25);
                    row.put("q75", q75);
                }
                row.put("min", vals.get(0));
                row.put("max", vals.get(n - 1));
                row.put("latestRunAt", String.valueOf(matching.get(0).getOrDefault("timestamp", "")));
                out.put(h, row);
            }
        }
        return out;
    }

    private Map<String, Map<String, Object>> calculateConsensusStats(
            List<Map<String, Object>> forecasts, List<String> horizons, BigDecimal anchorPrice, String tab) {
        Map<String, Map<String, Object>> stats = new LinkedHashMap<>();
        double thresholdPct = "LONG_TERM".equalsIgnoreCase(tab) ? 15.0 : 8.0;
        for (String h : horizons) {
            List<BigDecimal> vals = new ArrayList<>();
            for (Map<String, Object> f : forecasts) {
                Object mapObj = f.get("pricesByTimeframe");
                if (mapObj instanceof Map<?, ?> prices) {
                    Object val = lookupHorizonPrice(prices, h);
                    if (val != null) {
                        try {
                            vals.add(new BigDecimal(String.valueOf(val)));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (!vals.isEmpty()) {
                BigDecimal min = vals.stream().min(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
                BigDecimal max = vals.stream().max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
                BigDecimal sum = vals.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal mean = sum.divide(BigDecimal.valueOf(vals.size()), 2, RoundingMode.HALF_UP);
                double spreadPct = anchorPrice.compareTo(BigDecimal.ZERO) > 0
                    ? max.subtract(min).divide(anchorPrice, 6, RoundingMode.HALF_UP).doubleValue() * 100.0
                    : 0.0;
                long distinctCount = vals.stream().distinct().count();
                boolean hasDuplicates = vals.size() >= 2 && distinctCount < vals.size();
                String spreadFlag = spreadPct >= thresholdPct ? "HIGH_DISAGREEMENT"
                    : spreadPct >= (thresholdPct * 0.5) ? "MODERATE_SPLIT"
                    : "ALIGNED";
                String flag = hasDuplicates ? (spreadPct >= thresholdPct ? "IDENTICAL_HIGH_SPLIT" : "IDENTICAL_OUTPUTS")
                    : spreadFlag;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("mean", mean);
                row.put("min", min);
                row.put("max", max);
                row.put("spreadPct", round2(spreadPct));
                row.put("flag", flag);
                row.put("activeAgents", vals.size());
                row.put("effectiveAgents", distinctCount);
                row.put("totalAgents", forecasts.size());
                stats.put(h, row);
            }
        }
        return stats;
    }

    private Map<String, BigDecimal> calculateConsensus(List<Map<String, Object>> forecasts, List<String> horizons) {
        Map<String, BigDecimal> consensus = new LinkedHashMap<>();
        for (String h : horizons) {
            BigDecimal sum = BigDecimal.ZERO;
            int count = 0;
            for (Map<String, Object> f : forecasts) {
                Object mapObj = f.get("pricesByTimeframe");
                if (mapObj instanceof Map<?, ?> prices) {
                    Object val = lookupHorizonPrice(prices, h);
                    if (val != null) {
                        try {
                            sum = sum.add(new BigDecimal(String.valueOf(val)));
                            count++;
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            if (count > 0) {
                consensus.put(h, sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP));
            }
        }
        return consensus;
    }

    private static Object lookupHorizonPrice(Map<?, ?> prices, String h) {
        Object val = prices.get(h);
        if (val == null) {
            val = switch (h) {
                case "7d"  -> prices.get("1wk");
                case "30d" -> prices.get("1mo");
                default    -> null;
            };
        }
        return usablePrice(val);
    }

    /** A forecast must be a number above zero. Zero, negative or blank values count as missing so they cannot distort consensus or ranges. */
    private static Object usablePrice(Object val) {
        if (val == null) return null;
        try {
            BigDecimal b = new BigDecimal(String.valueOf(val).trim());
            return b.signum() > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Stocks only: the board has no code-fetched options/gamma data beyond the one-expiry put/call, so flag unlabelled options claims. */
    private List<String> optionsClaimFlags(List<Map<String, Object>> forecasts, String sym) {
        List<String> out = new ArrayList<>();
        if (sym == null || sym.endsWith("-USD")) return out;
        // When the board fetched the options sheet itself, put/call and implied vol are sourced; only gamma/dealer claims stay unverified
        OptCache oc = optionsCache.get(sym);
        boolean sheetFetched = oc != null && System.currentTimeMillis() - oc.atMs() < 30L * 60 * 1000;
        Pattern p = Pattern.compile(sheetFetched ? "gamma|dealer" : "put/call|put-call|gamma|open interest|options volume", Pattern.CASE_INSENSITIVE);
        for (Map<String, Object> f : forecasts) {
            boolean claim = false;
            for (Object v : f.values()) {
                if (v instanceof String s && p.matcher(s).find() && !s.toLowerCase().contains("unverified")) { claim = true; break; }
            }
            if (claim) out.add(String.valueOf(f.getOrDefault("agentName", "Unknown"))
                + (sheetFetched ? ": cites gamma/dealer positioning, which the board does not supply; treat as unverified"
                    : ": cites options/gamma figures for a stock that are web-reported and not checked by the board; treat as unverified"));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    /** Yahoo's chart feed has no marketState, so derive it from the session windows it does send. Missing data means CLOSED. */
    static String inferMarketState(Map<?, ?> meta, long nowSec) {
        if (!(meta.get("currentTradingPeriod") instanceof Map<?, ?> ctp)) return "CLOSED";
        long[] reg = tradingWindow(ctp.get("regular"));
        long[] pre = tradingWindow(ctp.get("pre"));
        long[] post = tradingWindow(ctp.get("post"));
        if (reg != null && nowSec >= reg[0] && nowSec < reg[1]) return "REGULAR";
        if (pre != null && nowSec >= pre[0] && nowSec < pre[1]) return "PRE";
        if (post != null && nowSec >= post[0] && nowSec < post[1]) return "POST";
        return "CLOSED";
    }

    private static long[] tradingWindow(Object o) {
        if (o instanceof Map<?, ?> m) {
            try { return new long[]{Long.parseLong(String.valueOf(m.get("start"))), Long.parseLong(String.valueOf(m.get("end")))}; }
            catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private QuoteResult fetchLiveQuote(String symbol, boolean forceRefresh) {
        long now = System.currentTimeMillis();
        long ttl = symbol.endsWith("-USD") ? CRYPTO_TTL_MS : EQUITY_TTL_MS;

        if (!forceRefresh) {
            CachedQuote cached = quoteCache.get(symbol);
            if (cached != null && (now - cached.cachedAtMs()) < ttl) {
                return cached.quote();
            }
        }

        try {
            Map<String, Object> res = restClient.get()
                .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?interval=1m&range=1d&includePrePost=true", symbol)
                .header("User-Agent", "Mozilla/5.0")
                .retrieve()
                .body(Map.class);

            if (res != null && res.get("chart") instanceof Map<?, ?> chart) {
                Object resultObj = chart.get("result");
                if (resultObj instanceof List<?> results && !results.isEmpty() && results.get(0) instanceof Map<?, ?> firstMap) {
                    String marketState = "CLOSED";
                    Instant asOf = Instant.now();
                    BigDecimal metaPrice = null;
                    if (firstMap.get("meta") instanceof Map<?, ?> meta) {
                        Object msObj = meta.get("marketState");
                        if (symbol.endsWith("-USD")) {
                            marketState = "LIVE";
                        } else if (msObj != null) {
                            marketState = String.valueOf(msObj);
                        } else {
                            marketState = inferMarketState(meta, System.currentTimeMillis() / 1000);
                        }
                        Object rmtObj = meta.get("regularMarketTime");
                        if (rmtObj != null) {
                            try {
                                asOf = Instant.ofEpochSecond(Long.parseLong(String.valueOf(rmtObj)));
                            } catch (NumberFormatException ignored) {}
                        }
                        Object priceObj = meta.get("regularMarketPrice");
                        if (priceObj != null) {
                            metaPrice = new BigDecimal(String.valueOf(priceObj)).setScale(2, RoundingMode.HALF_UP);
                        }
                    }
                    BigDecimal latestClose = extractLatestIntradayClose(firstMap);
                    BigDecimal finalPrice = latestClose != null ? latestClose : metaPrice;
                    boolean isCrypto = symbol.endsWith("-USD");
                    boolean isAfterHoursDiff = !isCrypto && latestClose != null && metaPrice != null
                        && latestClose.compareTo(metaPrice) != 0;
                    String source = isCrypto ? "LIVE"
                        : "REGULAR".equalsIgnoreCase(marketState) ? "LIVE"
                        : ("PRE".equalsIgnoreCase(marketState) || "POST".equalsIgnoreCase(marketState) || isAfterHoursDiff) ? "AFTER_HOURS"
                        : "CLOSED";
                    if (finalPrice != null) {
                        BigDecimal regClose = metaPrice != null ? metaPrice : finalPrice;
                        BigDecimal ahPrice = isAfterHoursDiff ? latestClose : null;
                        QuoteResult q = new QuoteResult(finalPrice, source, asOf, regClose, ahPrice);
                        quoteCache.put(symbol, new CachedQuote(q, now));
                        return q;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        BigDecimal fallback = switch (symbol) {
            case "^VIX" -> new BigDecimal("16.66");
            case "^GSPC" -> new BigDecimal("7322.94");
            case "QQQ" -> new BigDecimal("671.61");
            default -> SAMPLE_QUOTES.getOrDefault(symbol, new BigDecimal("0.00"));
        };
        return new QuoteResult(fallback, "FALLBACK", Instant.now(), fallback, null);
    }

    private BigDecimal extractLatestIntradayClose(Map<?, ?> firstMap) {
        if (!(firstMap.get("indicators") instanceof Map<?, ?> indicators)) return null;
        if (!(indicators.get("quote") instanceof List<?> quotes) || quotes.isEmpty()) return null;
        if (!(quotes.get(0) instanceof Map<?, ?> quoteObj)) return null;
        if (!(quoteObj.get("close") instanceof List<?> closes) || closes.isEmpty()) return null;

        for (int i = closes.size() - 1; i >= 0; i--) {
            Object val = closes.get(i);
            if (val != null) {
                try {
                    return new BigDecimal(String.valueOf(val)).setScale(2, RoundingMode.HALF_UP);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private double normalCdf(double z) {
        // Abramowitz & Stegun approximation for standard normal CDF
        double t = 1.0 / (1.0 + 0.2316419 * Math.abs(z));
        double d = 0.3989423 * Math.exp(-z * z / 2.0);
        double p = d * t * (0.3193815 + t * (-0.3565638 + t * (1.781478 + t * (-1.821256 + t * 1.330274))));
        return z > 0 ? 1.0 - p : p;
    }

    private BigDecimal round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private record QuoteResult(BigDecimal price, String source, Instant asOf, BigDecimal regularClosePrice, BigDecimal afterHoursPrice) {}
    private record CachedQuote(QuoteResult quote, long cachedAtMs) {}
    private record SignalResult(String color, String reason) {}
}