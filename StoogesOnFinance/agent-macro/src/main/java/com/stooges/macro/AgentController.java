package com.stooges.macro;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final String AGENT_ID = "agent-macro";
    private static final String DISPLAY_NAME = "Agent_Macro";
    private static final String PERSONA = "Macro / Fed Policy / Liquidity & Rates";
    private static final String GUT_CHECK_LENS = "Volatility & Liquidity Skeptic: check ^VIX, QQQ, and macro headlines to flag if this move is a real regime shift or just normal intraday noise where a 2x ETF chops traders up.";

    @Value("${gemini.api-key}")
    private String apiKey;

    @Value("${gemini.model:gemini-3.5-flash-lite}")
    private String model;

    @Value("${gemini.base-url:https://generativelanguage.googleapis.com/v1beta}")
    private String baseUrl;

    private final RestClient restClient = RestClient.create();
    private final ObjectMapper mapper = new ObjectMapper();

    private static class TokenUsage {
        long promptTokens = 0;
        long outputTokens = 0;
        long totalTokens = 0;

        void add(JsonNode usageMeta) {
            if (usageMeta == null || usageMeta.isMissingNode()) return;
            promptTokens += usageMeta.path("promptTokenCount").asLong(0);
            outputTokens += usageMeta.path("candidatesTokenCount").asLong(0);
            totalTokens += usageMeta.path("totalTokenCount").asLong(0);
        }

        Map<String, Object> toMap() {
            return Map.of(
                "promptTokens", promptTokens,
                "outputTokens", outputTokens,
                "totalTokens", totalTokens
            );
        }
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("agentId", AGENT_ID, "name", DISPLAY_NAME, "status", "UP");
    }

    @PostMapping("/round1")
    public Map<String, Object> round1(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "MU"));
        String tab = String.valueOf(req.getOrDefault("tab", "LONG_TERM"));
        String price = String.valueOf(req.getOrDefault("currentPrice", "0.00"));
        String wave1Query = String.valueOf(req.getOrDefault("wave1Query", ""));

        String prompt = """
            You are %s (%s) on the Stooges multi-agent council.
            You have live tools: getLiveQuote(symbol) and getPriceHistory(symbol, range) (5d, 1mo, 3mo)
            plus Google Search to verify live facts on %s (Dec 2026).
            Ticker: %s | Tab: %s | Live Anchor Price: $%s
            Search Focus: %s
            Give a concise 2-sentence initial thesis strictly from your %s lens, ONE Search Wave 2 query,
            and ONE sharp direct question to challenge the other agents.
            Respond STRICT JSON only:
            {"round1Message": "...", "wave2SuggestedQuery": "...", "questionToCouncil": "..."}
            """.formatted(DISPLAY_NAME, PERSONA, ticker, ticker, tab, price, wave1Query, PERSONA);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "round1Message", node.path("round1Message").asText(raw),
                "wave2SuggestedQuery", node.path("wave2SuggestedQuery").asText(ticker + " latest news Dec 2026"),
                "questionToCouncil", node.path("questionToCouncil").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "round1Message", raw,
                "wave2SuggestedQuery", ticker + " latest news Dec 2026",
                "questionToCouncil", "",
                "usage", usage.toMap()
            );
        }
    }

    @PostMapping("/exchange")
    public Map<String, Object> exchange(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "MU"));
        String tab = String.valueOf(req.getOrDefault("tab", "LONG_TERM"));
        String anchor = String.valueOf(req.getOrDefault("currentPrice", "0.00"));
        String questionFrom = String.valueOf(req.getOrDefault("fromAgent", ""));
        String questionText = String.valueOf(req.getOrDefault("question", ""));
        String myRound1 = String.valueOf(req.getOrDefault("myRound1", ""));

        String prompt = """
            You are %s (%s) on the Stooges council for %s (Tab: %s, Anchor: $%s).
            Your initial take: %s
            %s just asked/challenged you: "%s"
            Before answering, verify any disputed price/trend using getLiveQuote(symbol), getPriceHistory(symbol, range), or Google Search.
            Answer directly in 1-2 tight sentences using live facts.
            Respond STRICT JSON only:
            {"answer": "..."}
            """.formatted(DISPLAY_NAME, PERSONA, ticker, tab, anchor, myRound1, questionFrom, questionText);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            return Map.of(
                "agentName", DISPLAY_NAME,
                "answer", node.path("answer").asText(raw),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of("agentName", DISPLAY_NAME, "answer", raw, "usage", usage.toMap());
        }
    }

    @PostMapping("/finalize")
    public Map<String, Object> finalizeForecast(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "MU"));
        String tab = String.valueOf(req.getOrDefault("tab", "LONG_TERM"));
        BigDecimal anchor = new BigDecimal(String.valueOf(req.getOrDefault("currentPrice", "100.00")));
        Object wave2 = req.getOrDefault("wave2Queries", List.of());

        List<String> tfs = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");

        String tfTemplate = String.join(", ", tfs.stream().map(t -> "\"" + t + "\": 0.00").toList());
        String prompt = """
            You are %s (%s) finalizing your forecast for %s from live anchor price $%s.
            Use getLiveQuote(symbol), getPriceHistory(symbol, range), and Google Search to verify: %s
            Tab: %s | Timeframes: %s
            Output STRICT JSON only with EXACTLY ONE numeric price per timeframe (no bull/base/bear ranges):
            {
              "pricesByTimeframe": { %s },
              "rationale": "1-2 sentences anchored on $%s.",
              "wave2VerificationNote": "1 sentence on what Google Search and tools verified."
            }
            """.formatted(DISPLAY_NAME, PERSONA, ticker, anchor, wave2, tab, tfs, tfTemplate, anchor);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode root = mapper.readTree(stripFences(raw));
            Map<String, BigDecimal> prices = new LinkedHashMap<>();
            JsonNode pNode = root.path("pricesByTimeframe");
            for (String tf : tfs) {
                if (pNode.has(tf)) {
                    prices.put(tf, pNode.get(tf).decimalValue());
                }
            }
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "pricesByTimeframe", prices,
                "rationale", root.path("rationale").asText(""),
                "wave2VerificationNote", root.path("wave2VerificationNote").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "pricesByTimeframe", Map.of(),
                "rationale", "JSON parse error: " + e.getMessage(),
                "wave2VerificationNote", raw,
                "usage", usage.toMap()
            );
        }
    }

    // -------------------------------------------------------------------------
    // Iteration 5: 2x Leveraged ETF 8-Hour Risk-Desk Gut-Check
    // -------------------------------------------------------------------------
    @PostMapping("/gut-check")
    public Map<String, Object> gutCheck(@RequestBody Map<String, Object> req) {
        String etf = String.valueOf(req.getOrDefault("etf", "MUU"));
        String underlying = String.valueOf(req.getOrDefault("underlying", "MU"));
        String direction = String.valueOf(req.getOrDefault("direction", "2x Long"));
        String etfPrice = String.valueOf(req.getOrDefault("etfPrice", "0.00"));
        String undPrice = String.valueOf(req.getOrDefault("undPrice", "0.00"));
        String ruleNote = String.valueOf(req.getOrDefault("ruleNote", ""));
        String signal = String.valueOf(req.getOrDefault("signal", "YELLOW"));
        String signalReason = String.valueOf(req.getOrDefault("signalReason", ""));
        String limitPrice = String.valueOf(req.getOrDefault("limitPrice", "")).trim();
        String impulse = String.valueOf(req.getOrDefault("impulse", "Checking if I should stay cool or act.")).trim();

        String limitCtx = limitPrice.isEmpty() ? "None set" : "$" + limitPrice;

        String prompt = """
            You are %s acting as a blunt, disciplined 8-hour Risk-Desk coach for a daily-resetting leveraged ETF.
            Your Risk-Desk Lens: %s
            Position: %s (%s %s) | Live ETF Price: $%s | Live %s Price: $%s
            Watchlist Signal: %s (%s) | Rule / Notes: %s
            Active Sell Limit Order: %s
            Trader's current impulse: "%s"
            Check at most ^VIX and QQQ with getLiveQuote (do not stall on extra tool calls) to decide if this is
            normal 2x intraday noise/decay or a genuine macro regime break.
            Remember: daily-resetting 2x ETFs are 8-hour intraday vehicles. Your job is to keep the trader cool
            unless a hard rule or thesis actually broke.
            Choose EXACTLY ONE verdict from:
            - "BE_COOL" (no hard level broke; normal 2x wobble; step away and do nothing)
            - "STICK_WITH_LIMIT" (active sell limit is well-placed; do not cancel or tweak it on noise)
            - "TRIM" (price is in or near a trim/profit-taking zone; shave risk into strength)
            - "HARD_STOP" (predefined invalidation/stop level broke; act per rule)
            Respond STRICT JSON only:
            {"verdict": "BE_COOL", "message": "1-2 blunt sentences anchored on live facts.", "decayNote": "1 short note on 5d volatility/noise or catalyst."}
            """.formatted(DISPLAY_NAME, GUT_CHECK_LENS, etf, direction, underlying, etfPrice, underlying, undPrice, signal, signalReason, ruleNote, limitCtx, impulse);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            String verdict = node.path("verdict").asText("BE_COOL").trim().toUpperCase();
            if (!List.of("BE_COOL", "STICK_WITH_LIMIT", "TRIM", "HARD_STOP").contains(verdict)) {
                verdict = "BE_COOL";
            }
            String message = node.path("message").asText("").trim();
            if (message.isEmpty() || "{}".equals(message)) {
                System.err.println("GUT-CHECK EMPTY MESSAGE [" + DISPLAY_NAME + "] raw=" + raw);
                message = "No macro regime break flagged—stay cool and hold your predefined level.";
            }
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "verdict", verdict,
                "message", message,
                "decayNote", node.path("decayNote").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "verdict", "BE_COOL",
                "message", raw.isBlank() || "{}".equals(raw.trim())
                    ? "No macro regime break flagged—stay cool and hold your predefined level."
                    : raw,
                "decayNote", "",
                "usage", usage.toMap()
            );
        }
    }

    private String callGeminiAgentic(String prompt, TokenUsage usage) {
        String uri = baseUrl + "/models/" + model + ":generateContent?key=" + apiKey;

        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of(
            "role", "user",
            "parts", List.of(Map.of("text", prompt))
        ));

        Map<String, Object> quoteToolDecl = Map.of(
            "name", "getLiveQuote",
            "description", "Fetches the latest live market price for a ticker or index from Yahoo Finance (e.g., MU, NVDA, QQQ, ^VIX, ^GSPC, ETH-USD).",
            "parameters", Map.of(
                "type", "OBJECT",
                "properties", Map.of(
                    "symbol", Map.of("type", "STRING", "description", "Ticker symbol to look up")
                ),
                "required", List.of("symbol")
            )
        );

        Map<String, Object> historyToolDecl = Map.of(
            "name", "getPriceHistory",
            "description", "Fetches historical price summary (start, latest, high, low, % change) from Yahoo Finance.",
            "parameters", Map.of(
                "type", "OBJECT",
                "properties", Map.of(
                    "symbol", Map.of("type", "STRING", "description", "Ticker symbol (e.g., MU, QQQ, ^VIX)"),
                    "range", Map.of("type", "STRING", "description", "Time range: 5d, 1mo, or 3mo")
                ),
                "required", List.of("symbol", "range")
            )
        );

        List<Map<String, Object>> tools = List.of(
            Map.of("google_search", Map.of()),
            Map.of("function_declarations", List.of(quoteToolDecl, historyToolDecl))
        );

        try {
            // Increased from 3 to 6 steps so Macro can check ^VIX, QQQ, etc. and still emit final JSON
            for (int step = 0; step < 6; step++) {
                Map<String, Object> body = Map.of(
                    "contents", contents,
                    "tools", tools,
                    "toolConfig", Map.of("includeServerSideToolInvocations", true)
                );

                String resp = restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);

                JsonNode root = mapper.readTree(resp);
                usage.add(root.path("usageMetadata"));

                JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
                if (parts.isMissingNode() || !parts.isArray() || parts.isEmpty()) {
                    return "{}";
                }

                JsonNode fnCallPart = null;
                JsonNode fnCallNode = null;
                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        fnCallPart = part;
                        fnCallNode = part.get("functionCall");
                        break;
                    }
                }

                if (fnCallNode != null) {
                    String fnName = fnCallNode.path("name").asText("");
                    JsonNode args = fnCallNode.path("args");
                    Map<String, Object> toolResult = executeTool(fnName, args);

                    contents.add(Map.of(
                        "role", "model",
                        "parts", List.of(mapper.convertValue(fnCallPart, Map.class))
                    ));
                    contents.add(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of(
                            "functionResponse", Map.of(
                                "name", fnName,
                                "response", toolResult
                            )
                        ))
                    ));
                    continue;
                }

                for (JsonNode part : parts) {
                    if (part.has("text")) {
                        return part.get("text").asText("{}");
                    }
                }
            }
            System.err.println("GEMINI LOOP EXHAUSTED [" + DISPLAY_NAME + "]");
            return "{}";
        } catch (Exception e) {
            System.err.println("GEMINI ERROR [" + DISPLAY_NAME + "]: " + e.getMessage());
            return "{\"verdict\": \"BE_COOL\", \"message\": \"Gemini API call failed: " + e.getMessage().replace("\"", "'") + "\", \"decayNote\": \"\"}";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeTool(String fnName, JsonNode args) {
        String sym = args.path("symbol").asText("").trim().toUpperCase();
        if (sym.isBlank()) {
            return Map.of("error", "Missing symbol");
        }

        if ("getLiveQuote".equals(fnName)) {
            try {
                Map<String, Object> res = restClient.get()
                    .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?interval=1d&range=1d", sym)
                    .header("User-Agent", "Mozilla/5.0")
                    .retrieve()
                    .body(Map.class);
                if (res != null && res.get("chart") instanceof Map<?, ?> chart) {
                    if (chart.get("result") instanceof List<?> results && !results.isEmpty()) {
                        Map<?, ?> first = (Map<?, ?>) results.get(0);
                        Map<?, ?> meta = (Map<?, ?>) first.get("meta");
                        if (meta != null && meta.get("regularMarketPrice") != null) {
                            BigDecimal price = new BigDecimal(String.valueOf(meta.get("regularMarketPrice")))
                                .setScale(2, RoundingMode.HALF_UP);
                            return Map.of("symbol", sym, "price", price, "source", "LIVE");
                        }
                    }
                }
            } catch (Exception e) {
                return Map.of("symbol", sym, "error", e.getMessage());
            }
        }

        if ("getPriceHistory".equals(fnName)) {
            String range = args.path("range").asText("1mo").trim().toLowerCase();
            if (!List.of("5d", "1mo", "3mo").contains(range)) range = "1mo";
            try {
                Map<String, Object> res = restClient.get()
                    .uri("https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?interval=1d&range={range}", sym, range)
                    .header("User-Agent", "Mozilla/5.0")
                    .retrieve()
                    .body(Map.class);
                if (res != null && res.get("chart") instanceof Map<?, ?> chart) {
                    if (chart.get("result") instanceof List<?> results && !results.isEmpty()) {
                        Map<?, ?> first = (Map<?, ?>) results.get(0);
                        Map<?, ?> indicators = (Map<?, ?>) first.get("indicators");
                        List<Map<?, ?>> quoteList = (List<Map<?, ?>>) indicators.get("quote");
                        List<?> closes = (List<?>) quoteList.get(0).get("close");
                        List<Double> vals = closes.stream()
                            .filter(Objects::nonNull)
                            .map(o -> Double.parseDouble(String.valueOf(o)))
                            .toList();
                        if (!vals.isEmpty()) {
                            double start = vals.get(0);
                            double end = vals.get(vals.size() - 1);
                            double high = vals.stream().mapToDouble(Double::doubleValue).max().orElse(end);
                            double low = vals.stream().mapToDouble(Double::doubleValue).min().orElse(end);
                            double pct = start > 0 ? ((end - start) / start) * 100.0 : 0.0;
                            return Map.of(
                                "symbol", sym,
                                "range", range,
                                "startPrice", round2(start),
                                "latestPrice", round2(end),
                                "periodHigh", round2(high),
                                "periodLow", round2(low),
                                "pctChange", round2(pct) + "%"
                            );
                        }
                    }
                }
            } catch (Exception e) {
                return Map.of("symbol", sym, "range", range, "error", e.getMessage());
            }
        }

        return Map.of("error", "Unknown tool: " + fnName);
    }

    private BigDecimal round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP);
    }

    private String stripFences(String text) {
        String cleaned = text.replaceAll("(?s)```json\\s*", "")
                             .replaceAll("(?s)```\\s*", "")
                             .trim();
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return cleaned.substring(start, end + 1);
        }
        return cleaned;
    }
}