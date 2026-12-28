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
    private static final BigDecimal INPUT_RATE_PER_1M = new BigDecimal("0.10");
    private static final BigDecimal OUTPUT_RATE_PER_1M = new BigDecimal("0.40");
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
        "MU",      "MU Fact Sheet (as of Dec 2026): Trailing 4Q non-GAAP EPS ~$110.66 | FY27 Consensus EPS $175.05 (~4.3x fwd P/E at $760) | FY28 Consensus EPS $203.77 | FY29 Consensus EPS $194.68 | Non-GAAP GM ~87.0% (GAAP ~86.7%). Use ANNUALIZED FY27/FY28/FY29 EPS for forward multiples, NEVER single-quarter guidance ($43.50). Do NOT set unusable invalidation triggers like GM <50%.",
        "NVDA",    "NVDA Fact Sheet (as of Dec 2026): FY27 ends Jan 2027 (FY27 Consensus EPS ~$9.65 is nearly trailing). Use FY28 Consensus EPS $16.62 (~8.5x fwd P/E at $142) as the forward multiple.",
        "ETH-USD", "ETH-USD Crypto Fact Sheet (as of Dec 2026): Use LIVE spot price only; NO corporate EPS/P/E/buybacks. Label perp funding rate (8h OI-weighted), total OI, and options OI vs volume clearly. Do NOT treat cached risk-reversal (-7.7) as fresh.",
        "BTC-USD", "BTC-USD Crypto Fact Sheet (as of Dec 2026): Use LIVE spot price only; NO corporate EPS/P/E/buybacks. Do NOT treat options max-pain ($52k) as a 30-day price magnet."
    );

    // Dated near-term catalysts scoped by ticker
    private static final List<Map<String, String>> DATED_CATALYSTS = List.of(
        Map.of("date", "2026-12-28", "tickers", "MU, MUU", "event", "MU ex-dividend ($0.15/sh)"),
        Map.of("date", "2027-01-01", "tickers", "MU, MUU, NVDA, NVDU", "event", "Export Controls Modernization Act signing deadline"),
        Map.of("date", "2027-01-18", "tickers", "ETH-USD, ETHD, ETHU", "event", "Stablecoin rules milestone"),
        Map.of("date", "2027-01-26", "tickers", "ETH-USD, ETHD, ETHU", "event", "Ethereum Glamsterdam upgrade")
    );

    private List<Map<String, String>> filterCatalysts(String ticker) {
        if (ticker == null || ticker.isBlank()) return DATED_CATALYSTS;
        String u = ticker.trim().toUpperCase();
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> c : DATED_CATALYSTS) {
            if (c.get("tickers").toUpperCase().contains(u)) {
                out.add(c);
            }
        }
        return out;
    }

    // Rows 41-50 from your Robinhood Watchlist
    private static final List<Map<String, String>> LEVERAGED_WATCHLIST = List.of(
        Map.of("row", "41", "etf", "MUU",  "underlying", "MU",      "direction", "2x Long",  "ah", "YES", "spreadNote", "Hold 1,744.226 sh - $775 wall"),
        Map.of("row", "42", "etf", "NVDU", "underlying", "NVDA",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Hold 166.651 sh - S&P/export overhang"),
        Map.of("row", "43", "etf", "NVD",  "underlying", "NVDA",    "direction", "2x Short", "ah", "YES", "spreadNote", "Fade zone $150-$152"),
        Map.of("row", "44", "etf", "NBIG", "underlying", "NBIS",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Trigger >$108"),
        Map.of("row", "45", "etf", "GGLL", "underlying", "GOOG",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Starter zone $270-$275"),
        Map.of("row", "46", "etf", "HOOG", "underlying", "HOOD",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Reg hrs limit only"),
        Map.of("row", "47", "etf", "ETHD", "underlying", "ETH-USD", "direction", "2x Short", "ah", "YES", "spreadNote", "Hold 84 sh - stop ETH $1,600"),
        Map.of("row", "48", "etf", "ETHU", "underlying", "ETH-USD", "direction", "2x Long",  "ah", "YES", "spreadNote", "Trigger >$1,550-$1,600"),
        Map.of("row", "49", "etf", "SBIT", "underlying", "BTC-USD", "direction", "2x Short", "ah", "YES", "spreadNote", "Inverse BTC hedge"),
        Map.of("row", "50", "etf", "BITU", "underlying", "BTC-USD", "direction", "2x Long",  "ah", "YES", "spreadNote", "2x Long BTC")
    );

    public LiveBoardController(BoardProperties props) {
        this.props = props;
        this.restClient = RestClient.builder().build();
        loadBudgetState();
    }

    @GetMapping("/universe")
    public Map<String, Object> universe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("universe", props.getUniverse());
        out.put("catalysts", DATED_CATALYSTS);
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    @GetMapping("/history")
    public List<Map<String, Object>> history() {
        return loadHistory();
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
        for (Map<String, String> item : LEVERAGED_WATCHLIST) {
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

        for (Map<String, String> item : LEVERAGED_WATCHLIST) {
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
                BigDecimal ethRef = "BTC-USD".equals(und) ? new BigDecimal("48303.89") : new BigDecimal("1552.32"); // last regular close reference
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
        String ruleNote = LEVERAGED_WATCHLIST.stream()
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
            @RequestParam(required = false, defaultValue = "6mo") String focusHorizon) {

        SseEmitter emitter = new SseEmitter(180_000L);
        String sym = ticker.trim().toUpperCase();

        executor.execute(() -> {
            try {
                if (props.isStrictUniverseOnly() && !props.getUniverse().contains(sym)) {
                    sendSse(emitter, "error", Map.of("error", "Ticker not in strict Stooges universe: " + sym));
                    emitter.complete();
                    return;
                }

                QuoteResult quote = fetchLiveQuote(sym, true);
                BigDecimal anchorPrice = quote.regularClosePrice() != null ? quote.regularClosePrice() : quote.price();

                Map<String, BigDecimal> benchmarks = new LinkedHashMap<>();
                benchmarks.put("VIX", fetchLiveQuote("^VIX", false).price());
                benchmarks.put("SPX", fetchLiveQuote("^GSPC", false).price());
                benchmarks.put("QQQ", fetchLiveQuote("QQQ", false).price());

                List<String> horizons = tab.equals("LONG_TERM")
                    ? List.of("6mo", "1yr", "1.5yr", "2yr")
                    : List.of("1d", "7d", "30d");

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
                        : sym + " post-earnings drawdown 50 200 day moving average death cross export controls options flow Dec 2026");

                String ethFocus = ("ETH-USD".equals(sym) && "TACTICAL".equals(tab))
                    ? "For ETH-USD (crypto, NO corporate earnings/EPS/P/E): rely ONLY on derivatives, on-chain flows, perpetual funding rate, open interest, and options skew. Label Crypto Fear & Greed separately from VIX. Do NOT invent or repeat static support/resistance levels."
                    : "";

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
                                "roleDirective", FACT_SHEETS.getOrDefault(sym, "") + " If you are Agent_Quant, stress-test the bull case rigorously using technicals, valuation, and regulatory risks. Verify strike sanity on any options claim (e.g., do not cite a deep ITM put strike far above spot as a hedge)."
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

                List<CompletableFuture<Map<String, Object>>> finFutures = urls.stream()
                    .map(url -> CompletableFuture.supplyAsync(() -> {
                        Map<String, Object> f = restClient.post()
                            .uri(url + "/api/agent/finalize")
                            .body(Map.of(
                                "ticker", sym,
                                "tab", tab,
                                "currentPrice", anchorPrice,
                                "marketState", quote.source(),
                                "wave2Queries", wave2Queries,
                                "ethScenarioPrompt", ethFocus,
                                "roleDirective", FACT_SHEETS.getOrDefault(sym, "") + " Do NOT output smooth groupthink point forecasts. Include explicit Bear / Base / Bull range context bracketing spot, one coherent invalidation trigger, and state the EPS x P/E path behind any 2-year target. Speak in first person only."
                            ))
                            .retrieve()
                            .body(Map.class);
                        if (f != null) {
                            recordUsageFromResponse(f);
                            sendSse(emitter, "forecast", f);
                        }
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
                appendHistoryEntry(sym, tab, anchorPrice, consensus, forecasts);

                Map<String, Map<String, Object>> rolling5 = computeRollingMedianStats(sym, tab, horizons, 5);
                List<String> validationFlags = validateForecasts(forecasts, horizons, anchorPrice);
                sendSse(emitter, "done", Map.of(
                    "consensus", consensus,
                    "consensusStats", consensusStats,
                    "rollingMedian5", rolling5,
                    "validationFlags", validationFlags,
                    "catalysts", filterCatalysts(sym),
                    "budget", buildBudgetSnapshot()
                ));
                emitter.complete();
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    private synchronized void sendSse(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException ignored) {
        }
    }


    @PostMapping("/decide")
    @SuppressWarnings("unchecked")
    public Map<String, Object> decideEtf(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(defaultValue = "Mon open -> Tue close") String holdWindow,
            @RequestParam(defaultValue = "1") int samples) {

        String etfSym = etf.trim().toUpperCase();
        String undSym = underlying.trim().toUpperCase();
        int nSamples = Math.max(1, Math.min(5, samples));

        // 1. Fetch underlying & BOTH ETFs (Long + Inverse) for the unified Fact Sheet
        String longEtf = "ETH-USD".equals(undSym) ? "ETHU" : ("BTC-USD".equals(undSym) ? "BITU" : etfSym);
        String shortEtf = "ETH-USD".equals(undSym) ? "ETHD" : ("BTC-USD".equals(undSym) ? "SBIT" : etfSym);

        QuoteResult undQuote = fetchLiveQuote(undSym, true);
        QuoteResult longQuote = fetchLiveQuote(longEtf, true);
        QuoteResult shortQuote = fetchLiveQuote(shortEtf, true);
        BigDecimal undPrice = undQuote.price();

        // 2. Build ONE frozen FactSheet with Fact IDs (source of truth; agents cite IDs only)
        double annualVol = ANNUAL_VOL_BY_ASSET.getOrDefault(undSym, undSym.endsWith("-USD") ? 0.60 : 0.50);
        double dailySigma = annualVol / Math.sqrt(365.0);
        double estDecay2dPct = 0.5 * 2.0 * 1.0 * annualVol * annualVol * (2.0 / 365.0) * 100.0;

        // Short ETF risk strip (e.g. ETHD user stop at ETH $1,600)
        BigDecimal shortHeldQty = HELD_SHARES.getOrDefault(shortEtf, BigDecimal.ZERO);
        double shortStopUndDistPct = "ETH-USD".equals(undSym) && undPrice.doubleValue() > 0
            ? Math.max(0.0, (1600.0 - undPrice.doubleValue()) / undPrice.doubleValue())
            : 0.10;
        double shortSigma1d = dailySigma > 0 ? shortStopUndDistPct / dailySigma : 99.0;
        double shortTouch1d = Math.min(99.9, Math.round(2.0 * normalCdf(-shortSigma1d) * 1000.0) / 10.0);
        double shortTouch2d = Math.min(99.9, Math.round(2.0 * normalCdf(-shortSigma1d / Math.sqrt(2.0)) * 1000.0) / 10.0);
        double shortLossAtStopUsd = shortHeldQty.doubleValue() * shortQuote.price().doubleValue() * Math.min(1.0, 2.0 * shortStopUndDistPct);
        int shortOddsInN = shortTouch2d > 0 ? Math.max(1, (int) Math.round(100.0 / shortTouch2d)) : 999;

        // Long ETF risk strip (panel -20% stop)
        double longStopUndDistPct = 0.10;
        double longSigma1d = dailySigma > 0 ? longStopUndDistPct / dailySigma : 99.0;
        double longTouch1d = Math.min(99.9, Math.round(2.0 * normalCdf(-longSigma1d) * 1000.0) / 10.0);
        double longTouch2d = Math.min(99.9, Math.round(2.0 * normalCdf(-longSigma1d / Math.sqrt(2.0)) * 1000.0) / 10.0);
        int longOddsInN = longTouch2d > 0 ? Math.max(1, (int) Math.round(100.0 / longTouch2d)) : 999;

        Map<String, Object> factSheet = new LinkedHashMap<>();
        factSheet.put("F1_asOf", Instant.now().toString());
        factSheet.put("F2_underlying", undSym + " $" + undPrice + " (" + undQuote.source() + ")");
        factSheet.put("F3_annualIV_DVOL", round2(annualVol * 100.0) + "% (daily 1σ = " + round2(dailySigma * 100.0) + "%)");
        factSheet.put("F4_2xDecay_2d_both_ETFs", round2(estDecay2dPct) + "% (hurts BOTH " + longEtf + " and " + shortEtf + "; never an edge)");
        factSheet.put("F5_longRiskStrip_" + longEtf, "$" + longQuote.price() + " (" + longQuote.source() + ") | panel -20% stop: "
            + round2(longSigma1d) + "σ away, " + round2(longTouch2d) + "% 2d touch (about 1 in " + longOddsInN + ")");
        factSheet.put("F6_shortRiskStrip_" + shortEtf, "$" + shortQuote.price() + " (" + shortQuote.source() + ") | held: " + shortHeldQty + " sh | "
            + ("ETH-USD".equals(undSym) ? "stop ETH $1,600: " : "panel -20% stop: ")
            + round2(shortSigma1d) + "σ away, " + round2(shortTouch2d) + "% 2d touch (about 1 in " + shortOddsInN + "), est loss at stop ≈ $" + round2(shortLossAtStopUsd));
        factSheet.put("F7_overnightGapRule", "Fidelity 2x ETFs cannot trigger stops overnight; they gap at the 9:30 AM ET open.");
        factSheet.put("F8_catalysts", filterCatalysts(undSym));
        factSheet.put("F9_equityContextOnly_NOT_cryptoVol", Map.of(
            "VIX", fetchLiveQuote("^VIX", false).price(),
            "SPX", fetchLiveQuote("^GSPC", false).price(),
            "QQQ", fetchLiveQuote("QQQ", false).price()
        ));

        List<String> urls = props.getAgentUrls();
        // Run N samples (default 1, up to 5) on the UNDERLYING only
        Map<String, Integer> sampleVerdicts = new LinkedHashMap<>();
        List<Map<String, Object>> lastRound1 = List.of();
        List<Map<String, Object>> lastRound2 = List.of();
        Map<String, Object> lastJudge = Map.of();
        double lastWinConf = 0.0;
        String lastVerdict = "NO_TRADE";
        String lastSizeHint = "FULL";
        String lastRedTeamDissent = "";
        String lastMajorityLabel = "NO MAJORITY";

        for (int s = 0; s < nSamples; s++) {
            Map<String, Object> r1Payload = Map.of(
                "ticker", undSym,
                "etf", longEtf + "/" + shortEtf,
                "holdWindow", holdWindow,
                "factSheet", factSheet
            );
            List<Map<String, Object>> r1 = urls.stream()
                .map(url -> CompletableFuture.supplyAsync(() -> {
                    Map<String, Object> r = restClient.post()
                        .uri(url + "/api/agent/decide-r1")
                        .body(r1Payload)
                        .retrieve()
                        .body(Map.class);
                    if (r != null) recordUsageFromResponse(r);
                    return r;
                }, executor))
                .toList().stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();

            Map<String, Object> r2Payload = Map.of(
                "ticker", undSym,
                "holdWindow", holdWindow,
                "factSheet", factSheet,
                "round1", r1
            );
            List<Map<String, Object>> r2 = urls.stream()
                .map(url -> CompletableFuture.supplyAsync(() -> {
                    Map<String, Object> r = restClient.post()
                        .uri(url + "/api/agent/decide-r2")
                        .body(r2Payload)
                        .retrieve()
                        .body(Map.class);
                    if (r != null) recordUsageFromResponse(r);
                    return r;
                }, executor))
                .toList().stream().map(CompletableFuture::join).filter(Objects::nonNull).toList();

            // Voters = Macro + Fundamentals. Quant = red team (NOT compared to majority conf).
            String macroStance = "FLAT", fundStance = "FLAT", quantStance = "FLAT";
            int macroConf = 50, fundConf = 50;
            String quantCounter = "";
            for (Map<String, Object> r : r2) {
                String name = String.valueOf(r.getOrDefault("agentName", ""));
                String st = String.valueOf(r.getOrDefault("stance", "FLAT")).toUpperCase();
                int cf = Integer.parseInt(String.valueOf(r.getOrDefault("confidence", 50)));
                if (name.contains("Macro")) { macroStance = st; macroConf = cf; }
                else if (name.contains("Fundamentals")) { fundStance = st; fundConf = cf; }
                else if (name.contains("Quant")) { quantStance = st; quantCounter = String.valueOf(r.getOrDefault("strongestOpposing", "")); }
            }

            double votersMean = (macroConf + fundConf) / 2.0;
            String verdict = "NO_TRADE";
            String majLabel = "NO MAJORITY";
            if (macroStance.equals(fundStance) && ("LONG".equals(macroStance) || "SHORT".equals(macroStance))) {
                majLabel = "Voters agree " + macroStance + " (mean " + round2(votersMean) + ")";
                if (votersMean >= 65.0) {
                    verdict = macroStance;
                }
            }
            String sizeHint = (!"NO_TRADE".equals(verdict) && !quantStance.equals(verdict)) ? "HALF" : "FULL";
            String dissentNote = (!"NO_TRADE".equals(verdict) && !quantStance.equals(verdict))
                ? "RED TEAM DISSENT (" + quantStance + "): " + quantCounter : "";

            sampleVerdicts.merge(verdict, 1, Integer::sum);
            lastRound1 = r1; lastRound2 = r2; lastWinConf = votersMean;
            lastVerdict = verdict; lastSizeHint = sizeHint;
            lastRedTeamDissent = dissentNote; lastMajorityLabel = majLabel;
        }

        lastJudge = restClient.post()
            .uri(urls.get(0) + "/api/agent/judge")
            .body(Map.of(
                "ticker", undSym,
                "etf", longEtf + "/" + shortEtf,
                "holdWindow", holdWindow,
                "factSheet", factSheet,
                "round2", lastRound2
            ))
            .retrieve()
            .body(Map.class);
        if (lastJudge != null) recordUsageFromResponse(lastJudge);

        // Map unified verdict to the clicked ETF + user's held position
        BigDecimal heldQty = HELD_SHARES.getOrDefault(etfSym, BigDecimal.ZERO);
        boolean isShortEtf = direction.toLowerCase().contains("short");
        String positionAction = "NO HELD SHARES";
        if (heldQty.compareTo(BigDecimal.ZERO) > 0) {
            if ("NO_TRADE".equals(lastVerdict)) {
                positionAction = "NO CHANGE — HOLD " + heldQty + " sh " + etfSym + " (watch active stop; " + round2(shortTouch2d) + "% 2d touch, ≈$" + round2(shortLossAtStopUsd) + " loss)";
            } else if ((isShortEtf && "SHORT".equals(lastVerdict)) || (!isShortEtf && "LONG".equals(lastVerdict))) {
                positionAction = "HOLD / ADD (" + lastSizeHint + " size) " + heldQty + " sh " + etfSym;
            } else {
                positionAction = "CUT / TRIM " + heldQty + " sh " + etfSym + " (council opposes position)";
            }
        }

        // 8. Log verdict to history.json for future outcome scoring
        runCount.incrementAndGet();
        saveBudgetState();
        try {
            List<Map<String, Object>> list = new ArrayList<>(loadHistory());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("ticker", undSym + " (" + etfSym + ")");
            entry.put("tab", "DECIDE");
            entry.put("anchorPrice", undPrice);
            entry.put("verdict", lastVerdict);
            entry.put("sizeHint", lastSizeHint);
            entry.put("samples", nSamples);
            entry.put("sampleVerdicts", sampleVerdicts);
            entry.put("consensus", Map.of("verdict", lastVerdict));
            entry.put("agentTargets", lastRound2.stream().collect(LinkedHashMap::new,
                (m, r) -> m.put(String.valueOf(r.get("agentName")), r.get("stance") + " " + r.get("confidence")), Map::putAll));
            list.add(entry);
            mapper.writerWithDefaultPrettyPrinter().writeValue(HISTORY_FILE.toFile(), list);
        } catch (Exception ignored) {}

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("etf", etfSym);
        out.put("underlying", undSym);
        out.put("holdWindow", holdWindow);
        out.put("verdict", lastVerdict);
        out.put("majorityLabel", lastMajorityLabel);
        out.put("sizeHint", lastSizeHint);
        out.put("redTeamDissent", lastRedTeamDissent);
        out.put("meanConfidence", round2(lastWinConf));
        out.put("samples", nSamples);
        out.put("sampleVerdicts", sampleVerdicts);
        out.put("positionAction", positionAction);
        out.put("factSheet", factSheet);
        out.put("round1", lastRound1);
        out.put("round2", lastRound2);
        out.put("judge", lastJudge != null ? lastJudge : Map.of());
        out.put("budget", buildBudgetSnapshot());
        return out;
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
            : undSym + " post-earnings drawdown 50 200 day moving average export controls ex-dividend options flow Dec 2026";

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
        response.put("validationFlags", validateForecasts(forecasts, horizons, undPrice));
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
            @RequestParam(required = false, defaultValue = "6mo") String focusHorizon) {

        String sym = ticker.trim().toUpperCase();
        if (props.isStrictUniverseOnly() && !props.getUniverse().contains(sym)) {
            return Map.of("error", "Ticker not in strict Stooges universe: " + sym);
        }

        QuoteResult quote = fetchLiveQuote(sym, true);
        BigDecimal anchorPrice = quote.price();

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

        List<Map<String, Object>> forecasts = urls.stream()
            .map(url -> CompletableFuture.supplyAsync(() -> {
                Map<String, Object> f = restClient.post()
                    .uri(url + "/api/agent/finalize")
                    .body(Map.of(
                        "ticker", sym,
                        "tab", tab,
                        "currentPrice", anchorPrice,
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

        List<String> horizons = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");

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

    private synchronized void appendHistoryEntry(
            String ticker,
            String tab,
            BigDecimal anchorPrice,
            Map<String, BigDecimal> consensus,
            List<Map<String, Object>> forecasts) {
        try {
            List<Map<String, Object>> list = new ArrayList<>(loadHistory());
            Map<String, Object> agentTargets = new LinkedHashMap<>();
            for (Map<String, Object> f : forecasts) {
                Object name = f.get("agentName");
                Object prices = f.get("pricesByTimeframe");
                if (name != null && prices != null) {
                    agentTargets.put(String.valueOf(name), prices);
                }
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("timestamp", Instant.now().toString());
            entry.put("ticker", ticker);
            entry.put("tab", tab);
            entry.put("anchorPrice", anchorPrice);
            entry.put("consensus", consensus);
            entry.put("agentTargets", agentTargets);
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

        BigDecimal inputCost = BigDecimal.valueOf(prompt)
            .multiply(INPUT_RATE_PER_1M)
            .divide(ONE_MILLION, 8, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(output)
            .multiply(OUTPUT_RATE_PER_1M)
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

    private Object lookupHorizonPrice(Map<?, ?> prices, String h) {
        Object val = prices.get(h);
        if (val != null) return val;
        return switch (h) {
            case "7d"  -> prices.get("1wk");
            case "30d" -> prices.get("1mo");
            default    -> null;
        };
    }

    @SuppressWarnings("unchecked")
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