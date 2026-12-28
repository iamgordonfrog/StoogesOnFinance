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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.MediaType;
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
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    @GetMapping("/history")
    public List<Map<String, Object>> history() {
        return loadHistory();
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

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("row", item.get("row"));
            row.put("etf", etf);
            row.put("underlying", und);
            row.put("direction", item.get("direction"));
            row.put("etfPrice", etfQuote.price());
            row.put("etfSource", etfQuote.source());
            row.put("etfAsOf", etfQuote.asOf().toString());
            row.put("underlyingPrice", undQuote.price());
            row.put("undSource", undQuote.source());
            row.put("undAsOf", undQuote.asOf().toString());
            row.put("ahEligible", item.get("ah"));
            row.put("spreadNote", item.get("spreadNote"));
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

        String cleanImpulse = impulse.trim().isEmpty()
            ? "Checking if I should stay cool or adjust my position."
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

        String consensusVerdict = "BE_COOL";
        if (counts.getOrDefault("HARD_STOP", 0) >= 1) {
            consensusVerdict = "HARD_STOP";
        } else if (counts.getOrDefault("TRIM", 0) >= 2) {
            consensusVerdict = "TRIM";
        } else if (counts.getOrDefault("STICK_WITH_LIMIT", 0) >= 2) {
            consensusVerdict = "STICK_WITH_LIMIT";
        } else if (counts.getOrDefault("BE_COOL", 0) >= 2) {
            consensusVerdict = "BE_COOL";
        } else if (!counts.isEmpty()) {
            consensusVerdict = counts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("BE_COOL");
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
                    : new SignalResult("YELLOW", "Approaching fade zone");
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
                BigDecimal anchorPrice = quote.price();

                Map<String, BigDecimal> benchmarks = new LinkedHashMap<>();
                benchmarks.put("VIX", fetchLiveQuote("^VIX", false).price());
                benchmarks.put("SPX", fetchLiveQuote("^GSPC", false).price());
                benchmarks.put("QQQ", fetchLiveQuote("QQQ", false).price());

                List<String> horizons = tab.equals("LONG_TERM")
                    ? List.of("6mo", "1yr", "1.5yr", "2yr")
                    : List.of("1d", "7d", "30d");

                sendSse(emitter, "init", Map.of(
                    "ticker", sym,
                    "tab", tab,
                    "focusHorizon", focusHorizon,
                    "anchorPrice", anchorPrice,
                    "quoteSource", quote.source(),
                    "asOf", quote.asOf().toString(),
                    "benchmarks", benchmarks,
                    "horizons", horizons
                ));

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
                List<CompletableFuture<Map<String, Object>>> r1Futures = urls.stream()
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
                                "wave2Queries", wave2Queries,
                                "ethScenarioPrompt", ethFocus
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
                runCount.incrementAndGet();
                saveBudgetState();
                appendHistoryEntry(sym, tab, anchorPrice, consensus, forecasts);

                sendSse(emitter, "done", Map.of(
                    "consensus", consensus,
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

    @PostMapping("/predict-etf")
    @SuppressWarnings("unchecked")
    public Map<String, Object> predictEtf(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(defaultValue = "10000") BigDecimal trancheSize) {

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
            : undSym + " latest price action options flow gamma wall short term momentum Dec 2026";

        String ethFocus = "ETH-USD".equals(undSym)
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

        BigDecimal shares = etfPrice.compareTo(BigDecimal.ZERO) > 0
            ? trancheSize.divide(etfPrice, 0, RoundingMode.FLOOR)
            : BigDecimal.ZERO;

        for (Map.Entry<String, BigDecimal> entry : undConsensus.entrySet()) {
            if (undPrice.compareTo(BigDecimal.ZERO) <= 0) continue;
            String h = entry.getKey();
            BigDecimal avgUnd = entry.getValue();
            double pctMove = avgUnd.subtract(undPrice)
                .divide(undPrice, 6, RoundingMode.HALF_UP)
                .doubleValue();
            double etfMult = Math.max(0.05, 1.0 + (leverage * pctMove));
            BigDecimal impliedEtf = etfPrice.multiply(BigDecimal.valueOf(etfMult))
                .setScale(2, RoundingMode.HALF_UP);
            etfConsensus.put(h, impliedEtf);

            BigDecimal pnl = impliedEtf.subtract(etfPrice).multiply(shares)
                .setScale(2, RoundingMode.HALF_UP);
            pnlConsensus.put(h, pnl);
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
        response.put("etfConsensus", etfConsensus);
        response.put("pnlConsensus", pnlConsensus);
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
                    BigDecimal latestClose = extractLatestIntradayClose(firstMap);
                    if (latestClose != null) {
                        QuoteResult q = new QuoteResult(latestClose, "LIVE", Instant.now());
                        quoteCache.put(symbol, new CachedQuote(q, now));
                        return q;
                    }
                    if (firstMap.get("meta") instanceof Map<?, ?> meta) {
                        Object priceObj = meta.get("regularMarketPrice");
                        if (priceObj != null) {
                            BigDecimal price = new BigDecimal(String.valueOf(priceObj)).setScale(2, RoundingMode.HALF_UP);
                            QuoteResult q = new QuoteResult(price, "LIVE", Instant.now());
                            quoteCache.put(symbol, new CachedQuote(q, now));
                            return q;
                        }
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
        return new QuoteResult(fallback, "FALLBACK", Instant.now());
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

    private BigDecimal round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private record QuoteResult(BigDecimal price, String source, Instant asOf) {}
    private record CachedQuote(QuoteResult quote, long cachedAtMs) {}
    private record SignalResult(String color, String reason) {}
}