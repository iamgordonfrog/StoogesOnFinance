package com.stooges.board;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

@RestController
@RequestMapping("/api/board")
public class LiveBoardController {

    private final BoardProperties props;
    private final RestClient restClient;
    private final AtomicInteger runCount = new AtomicInteger(0);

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

    // Rows 41–50 from your Robinhood Watchlist
    private static final List<Map> LEVERAGED_WATCHLIST = List.of(
        Map.of("row", "41", "etf", "MUU",  "underlying", "MU",      "direction", "2x Long",  "ah", "YES", "spreadNote", "Hold 1,744.226 sh — $775 wall"),
        Map.of("row", "42", "etf", "NVDU", "underlying", "NVDA",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Hold 166.651 sh — S&P/export overhang"),
        Map.of("row", "43", "etf", "NVD",  "underlying", "NVDA",    "direction", "2x Short", "ah", "YES", "spreadNote", "Fade zone $150–$152"),
        Map.of("row", "44", "etf", "NBIG", "underlying", "NBIS",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Trigger >$108"),
        Map.of("row", "45", "etf", "GGLL", "underlying", "GOOG",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Starter zone $270–$275"),
        Map.of("row", "46", "etf", "HOOG", "underlying", "HOOD",    "direction", "2x Long",  "ah", "YES", "spreadNote", "Reg hrs limit only"),
        Map.of("row", "47", "etf", "ETHD", "underlying", "ETH-USD", "direction", "2x Short", "ah", "YES", "spreadNote", "Hold 84 sh — stop ETH $1,600"),
        Map.of("row", "48", "etf", "ETHU", "underlying", "ETH-USD", "direction", "2x Long",  "ah", "YES", "spreadNote", "Trigger >$1,550–$1,600"),
        Map.of("row", "49", "etf", "SBIT", "underlying", "BTC-USD", "direction", "2x Short", "ah", "YES", "spreadNote", "Inverse BTC hedge"),
        Map.of("row", "50", "etf", "BITU", "underlying", "BTC-USD", "direction", "2x Long",  "ah", "YES", "spreadNote", "2x Long BTC")
    );

    public LiveBoardController(BoardProperties props) {
        this.props = props;
        this.restClient = RestClient.builder().build();
    }

    @GetMapping("/universe")
    public Map<String, Object> universe() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("universe", props.getUniverse());
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    @GetMapping("/quote")
    public Map<String, Object> singleQuote(@RequestParam String symbol) {
        String sym = symbol.trim().toUpperCase();
        QuoteResult q = fetchLiveQuote(sym);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("symbol", sym);
        out.put("price", q.price());
        out.put("source", q.source());
        return out;
    }

    @GetMapping("/leveraged")
    public Map<String, Object> leveragedWatchlist() {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, QuoteResult> undCache = new LinkedHashMap<>();

        for (Map<String, String> item : LEVERAGED_WATCHLIST) {
            String etf = item.get("etf");
            String und = item.get("underlying");
            QuoteResult etfQuote = fetchLiveQuote(etf);
            QuoteResult undQuote = undCache.computeIfAbsent(und, this::fetchLiveQuote);

            SignalResult sig = evaluateSignal(etf, und, undQuote.price().doubleValue());

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("row", item.get("row"));
            row.put("etf", etf);
            row.put("underlying", und);
            row.put("direction", item.get("direction"));
            row.put("etfPrice", etfQuote.price());
            row.put("etfSource", etfQuote.source());
            row.put("underlyingPrice", undQuote.price());
            row.put("ahEligible", item.get("ah"));
            row.put("spreadNote", item.get("spreadNote"));
            row.put("signal", sig.color());
            row.put("signalReason", sig.reason());
            rows.add(row);
        }

        List<Map<String, Object>> battles = List.of(
            buildBattle("MU",      undCache.computeIfAbsent("MU", this::fetchLiveQuote).price(),      "$743–$755",      "$775–$778.65",  "5th rejection at $775 wall"),
            buildBattle("NVDA",    undCache.computeIfAbsent("NVDA", this::fetchLiveQuote).price(),    "$132.45–$134",   "$140–$142",     "Bouncing vs. export/S&P overhang"),
            buildBattle("NBIS",    undCache.computeIfAbsent("NBIS", this::fetchLiveQuote).price(),    "$88–$90.72",     "$98–$100 / $108","Pinned below broken $98–$100 shelf"),
            buildBattle("GOOG",    undCache.computeIfAbsent("GOOG", this::fetchLiveQuote).price(),    "$270–$275",      "$290–$295",     "Quiet defense above starter zone"),
            buildBattle("HOOD",    undCache.computeIfAbsent("HOOD", this::fetchLiveQuote).price(),    "$70–$72",        "$79–$81",       "Mid-range chop inside Dec band"),
            buildBattle("ETH-USD", undCache.computeIfAbsent("ETH-USD", this::fetchLiveQuote).price(), "$1,476 / $1,376","$1,545–$1,600", "ETHD hedge open; stop at $1,600"),
            buildBattle("BTC-USD", undCache.computeIfAbsent("BTC-USD", this::fetchLiveQuote).price(), "$44,877",        "$49,539",       "Holding green above $46k")
        );

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", rows);
        out.put("battles", battles);
        out.put("budget", buildBudgetSnapshot());
        return out;
    }

    private SignalResult evaluateSignal(String etf, String underlying, double px) {
        return switch (etf) {
            case "MUU" -> px >= 850.24
                ? new SignalResult("GREEN", "In RH/Fidelity trim zone ($" + round2(px) + ")")
                : px <= 748.0
                    ? new SignalResult("RED", "Testing floor <$748 — hold, no add")
                    : new SignalResult("YELLOW", "Chopping below $775–$778.65 wall");
            case "NVDU" -> px >= 142.0
                ? new SignalResult("GREEN", "Reclaimed $142+ cleanly")
                : px <= 131.0
                    ? new SignalResult("RED", "Lost $131 support")
                    : new SignalResult("YELLOW", "S&P/export overhang under $140");
            case "NVD" -> px >= 150.0
                ? new SignalResult("GREEN", "Inside $150–$152 short-fade zone")
                : px <= 140.0
                    ? new SignalResult("RED", "Too low for short fade ($150–$152)")
                    : new SignalResult("YELLOW", "Approaching fade zone");
            case "NBIG" -> px >= 108.0
                ? new SignalResult("GREEN", "Breakout >$108 triggered")
                : px < 98.0
                    ? new SignalResult("RED", "Below broken $98–$100 shelf")
                    : new SignalResult("YELLOW", "Testing $98–$100 resistance");
            case "GGLL" -> px >= 270.0 && px <= 276.0
                ? new SignalResult("GREEN", "In $270–$275 starter zone")
                : px < 260.0
                    ? new SignalResult("RED", "Near 52w low ($255.83)")
                    : new SignalResult("YELLOW", "Above $275 dip-buy zone");
            case "HOOG" -> px >= 80.0
                ? new SignalResult("GREEN", "Cleared $80 breakout")
                : px < 70.0
                    ? new SignalResult("RED", "Lost $70 floor")
                    : new SignalResult("YELLOW", "Mid-range chop ($70–$80)");
            case "ETHD" -> px < 1545.0
                ? new SignalResult("GREEN", "Short working; stop at ETH $1,600")
                : px >= 1600.0
                    ? new SignalResult("RED", "STOP HIT — ETH >= $1,600")
                    : new SignalResult("YELLOW", "Approaching $1,600 stop alert");
            case "ETHU" -> px >= 1550.0
                ? new SignalResult("GREEN", "Breakout >$1,550 confirmed")
                : px <= 1480.0
                    ? new SignalResult("RED", "Fading toward $1,476 support")
                    : new SignalResult("YELLOW", "No-trade middle band ($1,480–$1,550)");
            case "SBIT" -> px < 44500.0
                ? new SignalResult("GREEN", "BTC broke below $44.5k support")
                : px > 48000.0
                    ? new SignalResult("RED", "BTC holding strong above $48k")
                    : new SignalResult("YELLOW", "BTC holding ~$46k mid-range");
            case "BITU" -> px >= 49000.0
                ? new SignalResult("GREEN", "BTC breakout >$49k")
                : px < 44500.0
                    ? new SignalResult("RED", "BTC lost $44.5k floor")
                    : new SignalResult("YELLOW", "Grinding inside $45k–$49k");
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

    @PostMapping("/predict-etf")
    @SuppressWarnings("unchecked")
    public Map<String, Object> predictEtf(
            @RequestParam String etf,
            @RequestParam String underlying,
            @RequestParam String direction,
            @RequestParam(defaultValue = "10000") BigDecimal trancheSize) {

        String etfSym = etf.trim().toUpperCase();
        String undSym = underlying.trim().toUpperCase();

        QuoteResult etfQuote = fetchLiveQuote(etfSym);
        QuoteResult undQuote = fetchLiveQuote(undSym);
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

        List<Map<String, Object>> round1 = new ArrayList<>();
        List<String> wave2Queries = new ArrayList<>();
        for (String url : props.getAgentUrls()) {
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
            if (r != null) {
                round1.add(r);
                Object q2 = r.get("wave2SuggestedQuery");
                if (q2 != null && !String.valueOf(q2).isBlank()) {
                    wave2Queries.add(String.valueOf(q2));
                }
            }
        }

        List<Map<String, Object>> dialogue = new ArrayList<>();
        for (int i = 0; i < round1.size(); i++) {
            Map<String, Object> asker = round1.get(i);
            String question = String.valueOf(asker.getOrDefault("questionToCouncil", "")).trim();
            if (question.isEmpty()) continue;

            int targetIdx = (i + 1) % props.getAgentUrls().size();
            String targetUrl = props.getAgentUrls().get(targetIdx);
            Map<String, Object> targetR1 = round1.get(targetIdx);

            Map<String, Object> reply = restClient.post()
                .uri(targetUrl + "/api/agent/exchange")
                .body(Map.of(
                    "ticker", undSym,
                    "tab", tab,
                    "currentPrice", undPrice,
                    "fromAgent", String.valueOf(asker.get("agentName")),
                    "question", question,
                    "peerContext", String.valueOf(targetR1.getOrDefault("rationale", ""))
                ))
                .retrieve()
                .body(Map.class);

            if (reply != null) {
                dialogue.add(Map.of(
                    "from", String.valueOf(asker.get("agentName")),
                    "to", String.valueOf(reply.get("agentName")),
                    "question", question,
                    "answer", String.valueOf(reply.get("answer"))
                ));
            }
        }

        List<Map<String, Object>> forecasts = new ArrayList<>();
        for (String url : props.getAgentUrls()) {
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
            if (f != null) forecasts.add(f);
        }

        List<String> horizons = List.of("1d", "7d", "30d");
        Map<String, BigDecimal> undConsensus = new LinkedHashMap<>();
        Map<String, BigDecimal> etfConsensus = new LinkedHashMap<>();
        Map<String, BigDecimal> pnlConsensus = new LinkedHashMap<>();

        BigDecimal shares = etfPrice.compareTo(BigDecimal.ZERO) > 0
            ? trancheSize.divide(etfPrice, 0, RoundingMode.FLOOR)
            : BigDecimal.ZERO;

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
            if (count > 0 && undPrice.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal avgUnd = sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP);
                undConsensus.put(h, avgUnd);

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
        }

        runCount.incrementAndGet();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("etf", etfSym);
        response.put("underlying", undSym);
        response.put("direction", direction);
        response.put("leverage", leverage);
        response.put("etfPrice", etfPrice);
        response.put("undPrice", undPrice);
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

        QuoteResult quote = fetchLiveQuote(sym);
        BigDecimal anchorPrice = quote.price();

        Map<String, BigDecimal> benchmarks = new LinkedHashMap<>();
        benchmarks.put("VIX", fetchLiveQuote("^VIX").price());
        benchmarks.put("SPX", fetchLiveQuote("^GSPC").price());
        benchmarks.put("QQQ", fetchLiveQuote("QQQ").price());

        String wave1Query;
        if ("ETH-USD".equals(sym) && "TACTICAL".equals(tab)) {
            wave1Query = "Ethereum ETH liquidation heatmap funding rate open interest Deribit max pain ETF flows Dec 2026";
        } else if ("LONG_TERM".equals(tab)) {
            wave1Query = sym + " FY2027 FY2028 earnings guidance revenue gross margin buybacks Dec 2026";
        } else {
            wave1Query = sym + " latest price action options flow gamma wall short term momentum Dec 2026";
        }

        String ethFocus = "ETH-USD".equals(sym) && "TACTICAL".equals(tab)
            ? "Instead of giving only a single point price, evaluate 24h-7d probability odds (%) for: "
              + "1) Squeeze Up (>$1,550 toward $1,600 ETHD stop), "
              + "2) Chop ($1,475-$1,550), and "
              + "3) Flush Down (<$1,475 toward $1,376.92 DCA bid). "
              + "Cite liquidation imbalance, funding rate, and Deribit options max pain in wave2VerificationNote."
            : "";

        List<Map<String, Object>> round1 = new ArrayList<>();
        List<String> wave2Queries = new ArrayList<>();
        for (String url : props.getAgentUrls()) {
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
                round1.add(r);
                Object q2 = r.get("wave2SuggestedQuery");
                if (q2 != null && !String.valueOf(q2).isBlank()) {
                    wave2Queries.add(String.valueOf(q2));
                }
            }
        }

        List<Map<String, Object>> dialogue = new ArrayList<>();
        for (int i = 0; i < round1.size(); i++) {
            Map<String, Object> asker = round1.get(i);
            String question = String.valueOf(asker.getOrDefault("questionToCouncil", "")).trim();
            if (question.isEmpty()) continue;

            int targetIdx = (i + 1) % props.getAgentUrls().size();
            String targetUrl = props.getAgentUrls().get(targetIdx);
            Map<String, Object> targetR1 = round1.get(targetIdx);

            Map<String, Object> reply = restClient.post()
                .uri(targetUrl + "/api/agent/exchange")
                .body(Map.of(
                    "ticker", sym,
                    "tab", tab,
                    "currentPrice", anchorPrice,
                    "fromAgent", String.valueOf(asker.get("agentName")),
                    "question", question,
                    "peerContext", String.valueOf(targetR1.getOrDefault("rationale", ""))
                ))
                .retrieve()
                .body(Map.class);

            if (reply != null) {
                dialogue.add(Map.of(
                    "from", String.valueOf(asker.get("agentName")),
                    "to", String.valueOf(reply.get("agentName")),
                    "question", question,
                    "answer", String.valueOf(reply.get("answer"))
                ));
            }
        }

        List<Map<String, Object>> forecasts = new ArrayList<>();
        for (String url : props.getAgentUrls()) {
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
            if (f != null) forecasts.add(f);
        }

        List<String> horizons = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");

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

        runCount.incrementAndGet();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ticker", sym);
        response.put("tab", tab);
        response.put("focusHorizon", focusHorizon);
        response.put("anchorPrice", anchorPrice);
        response.put("quoteSource", quote.source());
        response.put("benchmarks", benchmarks);
        response.put("horizons", horizons);
        response.put("round1", round1);
        response.put("dialogue", dialogue);
        response.put("forecasts", forecasts);
        response.put("consensus", consensus);
        response.put("budget", buildBudgetSnapshot());
        return response;
    }

    private Object lookupHorizonPrice(Map<?, ?> prices, String h) {
        Object val = prices.get(h);
        if (val != null) return val;
        // Fallback to legacy agent keys so 7d/30d never render as $-
        return switch (h) {
            case "7d"  -> prices.get("1wk");
            case "30d" -> prices.get("1mo");
            default    -> null;
        };
    }

    private Map<String, Object> buildBudgetSnapshot() {
        int runs = runCount.get();
        BigDecimal starting = props.getBudget().getStartingBudget();
        BigDecimal perRun = props.getBudget().getEstimatedCostPerRun();
        BigDecimal spent = perRun.multiply(BigDecimal.valueOf(runs)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal remaining = starting.subtract(spent).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        Map<String, Object> b = new LinkedHashMap<>();
        b.put("startingBudget", starting.setScale(2, RoundingMode.HALF_UP));
        b.put("estimatedCostPerRun", perRun.setScale(2, RoundingMode.HALF_UP));
        b.put("runsCompleted", runs);
        b.put("spent", spent);
        b.put("remaining", remaining);
        return b;
    }

    @SuppressWarnings("unchecked")
    private QuoteResult fetchLiveQuote(String symbol) {
        try {
            Map<String, Object> res = restClient.get()
                .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?interval=1d&range=1d", symbol)
                .header("User-Agent", "Mozilla/5.0")
                .retrieve()
                .body(Map.class);

            if (res != null && res.get("chart") instanceof Map<?, ?> chart) {
                Object resultObj = chart.get("result");
                if (resultObj instanceof List<?> results && !results.isEmpty()) {
                    Object first = results.get(0);
                    if (first instanceof Map<?, ?> firstMap && firstMap.get("meta") instanceof Map<?, ?> meta) {
                        Object priceObj = meta.get("regularMarketPrice");
                        if (priceObj != null) {
                            BigDecimal price = new BigDecimal(String.valueOf(priceObj))
                                .setScale(2, RoundingMode.HALF_UP);
                            return new QuoteResult(price, "LIVE");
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
        return new QuoteResult(fallback, "FALLBACK");
    }

    private BigDecimal round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private record QuoteResult(BigDecimal price, String source) {}
    private record SignalResult(String color, String reason) {}
}
