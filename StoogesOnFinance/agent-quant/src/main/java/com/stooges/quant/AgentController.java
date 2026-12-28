package com.stooges.quant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final String AGENT_ID = "agent-quant";
    private static final String DISPLAY_NAME = "Agent_Quant";
    private static final String PERSONA = "Tape / Technicals / Options Flow (MANDATORY DEVIL'S ADVOCATE & BEAR CASE)";
    private static final String GUT_CHECK_LENS = "Volatility-Decay & Tape Mechanic: call getPriceHistory(underlying, '5d') and getPriceHistory(etf, '5d') to compare realized swing/chop against the predefined support/resistance rule and stop level.";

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
        String roleDirective = String.valueOf(req.getOrDefault("roleDirective", "")).trim();
        String ethScenarioPrompt = String.valueOf(req.getOrDefault("ethScenarioPrompt", "")).trim();

        String prompt = """
            You are %s (%s) on the Stooges multi-agent council.
            CRITICAL: Retrieve live data FIRST using getLiveQuote(%s), getPriceHistory(%s, "1mo"), and Google Search
            BEFORE writing any claim. Check marketState/timestamp on quotes—do NOT call a closed-market price LIVE.
            Verify latest 10-Q/earnings figures, peak-cycle margin risk, forward P/E consistency, and upcoming regulatory/ex-div catalysts (e.g., export controls, Dec 2026).
            Ticker: %s | Tab: %s | Anchor Price: $%s
            Search Focus: %s
            %s
            %s
            Give a concise 2-sentence initial thesis strictly from your %s lens (noting both bull drivers and cycle/regulatory risks),
            ONE Search Wave 2 query, and ONE sharp direct question to challenge the other agents.
            Respond STRICT JSON only:
            {"round1Message": "...", "wave2SuggestedQuery": "...", "questionToCouncil": "..."}
            """.formatted(
                DISPLAY_NAME, PERSONA, ticker, ticker, ticker, tab, price, wave1Query,
                roleDirective.isEmpty() ? "" : "Role Directive: " + roleDirective,
                ethScenarioPrompt.isEmpty() ? "" : "Scenario Focus: " + ethScenarioPrompt,
                PERSONA
            );

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "round1Message", node.path("round1Message").asText(raw),
                "wave2SuggestedQuery", node.path("wave2SuggestedQuery").asText(ticker + " latest 10-Q guidance export controls Dec 2026"),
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
            Before answering, verify any disputed price/margin/catalyst using getLiveQuote(symbol), getPriceHistory(symbol, range), or Google Search.
            If new data contradicts your earlier take, acknowledge the contradiction explicitly.
            If the challenged data or reasoning holds up, explicitly concede or update your stance instead of defending blindly.
            Answer directly in 1-2 tight sentences using verified facts.
            Respond STRICT JSON only:
            {"answer": "...", "updatedStance": false}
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
        String roleDirective = String.valueOf(req.getOrDefault("roleDirective", "")).trim();
        String ethScenarioPrompt = String.valueOf(req.getOrDefault("ethScenarioPrompt", "")).trim();

        List<String> tfs = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");

        String tfTemplate = String.join(", ", tfs.stream().map(t -> "\"" + t + "\": 0.00").toList());
        String prompt = """
            You are %s (%s) finalizing your forecast for %s from anchor price $%s.
            Use getLiveQuote(symbol), getPriceHistory(symbol, range), and Google Search to verify: %s
            Tab: %s | Timeframes: %s
            %s
            %s
            RULES:
            1. BALANCED SKEPTIC MANDATE: Stress-test the bull case rigorously using technicals, valuation, and regulatory risks from anchorPrice ($%s). At least ONE short-term or risk-weighted case must show downside, and your numeric targets MUST match your prose (no bullish text with bearish numbers or vice versa).
            2. In "rationale", state an explicit Bear / Base / Bull range that BRACKETS anchorPrice (Bear < anchorPrice < Bull), do NOT extrapolate straight-line equal steps across horizons, and include ONE coherent invalidation trigger (remember: lower EPS RAISES P/E). For equities ONLY, use ANNUALIZED full-year EPS (NEVER plug a single quarter like $42 or $43.50 into an annual P/E; for NVDA whose FY27 ends in January, use FY28 forward EPS) and do not treat a single analyst tweet (e.g., death-cross -40%% drop) as established canon or invent unverified claims. For crypto (-USD), NEVER mention earnings, EPS, P/E, or buybacks. Always speak strictly in FIRST PERSON.
            3. In "wave2VerificationNote", cite exact verified numbers with explicit definitions (trailing 4Q vs FY27/FY28 consensus EPS, Put/Call labeled as OI vs Volume with expiry, Net Gamma with explicit units, spot vs contract pricing, and marketState). Never cite another agent's R1 claim as independent proof. Ensure every horizon forecast sits inside your stated Bear–Bull range and spell it "Bear/Base/Bull" (never "Url").
            Output STRICT JSON only with EXACTLY ONE numeric base price per timeframe:
            {
              "pricesByTimeframe": { %s },
              "rationale": "1-2 sentences anchored on $%s with Bear/Base/Bull range + invalidation trigger.",
              "wave2VerificationNote": "1 sentence on verified facts & marketState."
            }
            """.formatted(
                DISPLAY_NAME, PERSONA, ticker, anchor, wave2, tab, tfs,
                roleDirective.isEmpty() ? "" : "Role Directive: " + roleDirective,
                ethScenarioPrompt.isEmpty() ? "" : "Scenario Focus: " + ethScenarioPrompt,
                anchor,
                tfTemplate, anchor
            );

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
            Position: %s (%s %s) | ETF Price: $%s | %s Price: $%s
            Watchlist Signal: %s (%s) | Rule / Notes: %s
            Active Sell Limit Order: %s
            Trader's current impulse: "%s"
            Before answering, use getPriceHistory(symbol, "5d") or getLiveQuote(symbol) / Google Search as needed
            to check if this is normal 2x intraday noise/decay or a genuine level/thesis break.
            Note any upcoming event/catalyst (ex-dividend, earnings, regulatory/export deadline).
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
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "verdict", verdict,
                "message", node.path("message").asText(raw),
                "decayNote", node.path("decayNote").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "verdict", "BE_COOL",
                "message", raw,
                "decayNote", "",
                "usage", usage.toMap()
            );
        }
    }


    @PostMapping("/decide-r1")
    public Map<String, Object> decideRound1(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String etf = String.valueOf(req.getOrDefault("etf", "ETHD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Object factSheet = req.getOrDefault("factSheet", Map.of());

        String prompt = """
            You are %s (%s) on the Stooges 2x Decision Desk.
            Your Role Subset: %s
            Target: %s (2x ETF: %s) | Hold Window: %s
            FROZEN FACT SHEET (cite fact IDs like F2, F4, F6 ONLY. Never quote a number not in the fact sheet. 2x daily-reset drag hurts BOTH Long and Inverse ETFs—it is never an edge for either. Fidelity stops cannot fire overnight; they gap at the 9:30 ET open. Catalysts >7 days away are irrelevant to a 2-day hold unless you explain the mechanism. Ban circular arguments like "price is above the stop distance".):
            %s

            Round 1 Task:
            Take a clear stance (LONG, SHORT, or FLAT) on the UNDERLYING (%s) for the hold window %s.
            Provide confidence 0-100, EXACTLY 3 evidence bullets referencing ONLY the Fact Sheet (or clearly sourced web facts),
            and ONE measurable invalidation condition inside the hold window.
            Respond STRICT JSON only:
            {"stance": "FLAT", "confidence": 50, "bullets": ["...", "...", "..."], "invalidation": "..."}
            """.formatted(DISPLAY_NAME, PERSONA, "Price levels, 5d/20d moves, realized vol, stop distance in sigma, and touch probability.", ticker, etf, holdWindow, factSheet, ticker, holdWindow);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode n = mapper.readTree(stripFences(raw));
            String stance = n.path("stance_final").asText(n.path("stance").asText("FLAT")).trim().toUpperCase();
            if (!List.of("LONG", "SHORT", "FLAT").contains(stance)) stance = "FLAT";
            int conf = Math.max(0, Math.min(100, n.path("conf_final").asInt(n.path("confidence").asInt(50))));
            List<String> bullets = new ArrayList<>();
            if (n.path("bullets").isArray()) {
                n.path("bullets").forEach(b -> bullets.add(b.asText("")));
            }
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "stance", stance,
                "confidence", conf,
                "bullets", bullets,
                "invalidation", n.path("invalidation").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "stance", "FLAT",
                "confidence", 40,
                "bullets", List.of("Parse fallback: " + raw),
                "invalidation", "",
                "usage", usage.toMap()
            );
        }
    }

    @PostMapping("/decide-r2")
    public Map<String, Object> decideRound2(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Object factSheet = req.getOrDefault("factSheet", Map.of());
        Object allR1 = req.getOrDefault("round1", List.of());

        String prompt = """
            You are %s (%s) in Round 2 (real debate) for %s | Hold Window: %s.
            FROZEN FACT SHEET: %s
            ALL ROUND 1 STANCES: %s

            Task:
            1. Quote the STRONGEST opposing point made by another agent in Round 1.
            2. State plainly what point you drop or update (or why you hold firm).
            3. Give your updated stance (LONG, SHORT, or FLAT) and updated confidence (0-100).
            Do NOT concede just to be polite—only update if the evidence warrants it.
            Respond STRICT JSON only:
            {"strongestOpposing": "...", "rebuttalOrUpdate": "...", "stance_R1": "FLAT", "conf_R1": 50, "stance_final": "FLAT", "conf_final": 50, "what_changed": "none or specific delta"}
            """.formatted(DISPLAY_NAME, PERSONA, ticker, holdWindow, factSheet, allR1);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode n = mapper.readTree(stripFences(raw));
            String stance = n.path("stance_final").asText(n.path("stance").asText("FLAT")).trim().toUpperCase();
            if (!List.of("LONG", "SHORT", "FLAT").contains(stance)) stance = "FLAT";
            int conf = Math.max(0, Math.min(100, n.path("conf_final").asInt(n.path("confidence").asInt(50))));
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "strongestOpposing", n.path("strongestOpposing").asText(""),
                "rebuttalOrUpdate", n.path("rebuttalOrUpdate").asText(""),
                "stance", stance,
                "confidence", conf,
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "strongestOpposing", "",
                "rebuttalOrUpdate", raw,
                "stance", "FLAT",
                "confidence", 40,
                "usage", usage.toMap()
            );
        }
    }

    @PostMapping("/judge")
    public Map<String, Object> judgeDecision(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String etf = String.valueOf(req.getOrDefault("etf", "ETHD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Object factSheet = req.getOrDefault("factSheet", Map.of());
        Object r2 = req.getOrDefault("round2", List.of());

        String prompt = """
            You are the impartial Stooges JUDGE for %s (2x ETF: %s | Hold Window: %s).
            Do NOT forecast prices. Your job is strictly to audit the debate.
            FROZEN FACT SHEET: %s
            ROUND 2 FINAL VOTES & REBUTTALS: %s

            Task:
            1. State the 1 core CRUX as a MEASURABLE condition (e.g., "ETH holds >$1,548 at the open"), NOT a question.
            2. Flag ONLY claims that are factually wrong or NOT in the Frozen Fact Sheet (empty list is fine). Do NOT flag correct claims.
            3. Summarize the minority report (strongest dissenting argument).
            4. Note that the final verdict (LONG / SHORT / NO_TRADE) is enforced by code (2/3 majority AND mean confidence >= 65).
            Respond STRICT JSON only:
            {"crux": "...", "flaggedClaims": ["..."], "minorityReport": "..."}
            """.formatted(ticker, etf, holdWindow, factSheet, r2);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiAgentic(prompt, usage);
        try {
            JsonNode n = mapper.readTree(stripFences(raw));
            List<String> flags = new ArrayList<>();
            if (n.path("flaggedClaims").isArray()) {
                n.path("flaggedClaims").forEach(f -> flags.add(f.asText("")));
            }
            return Map.of(
                "crux", n.path("crux").asText(""),
                "flaggedClaims", flags,
                "minorityReport", n.path("minorityReport").asText(""),
                "usage", usage.toMap()
            );
        } catch (Exception e) {
            return Map.of(
                "crux", raw,
                "flaggedClaims", List.of(),
                "minorityReport", "",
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
            "description", "Fetches the latest quote, marketState (REGULAR/PRE/POST/CLOSED), and market timestamp from Yahoo Finance.",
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
                            boolean isCryptoMs = sym.endsWith("-USD");
                            Object msRaw = meta.get("marketState");
                            String marketState = isCryptoMs ? "LIVE (24/7)" : (msRaw != null ? String.valueOf(msRaw) : "CLOSED");
                            Object rmt = meta.get("regularMarketTime");
                            String marketTime = rmt != null
                                ? Instant.ofEpochSecond(Long.parseLong(String.valueOf(rmt))).toString()
                                : Instant.now().toString();
                            boolean isCrypto = sym.endsWith("-USD");
                            String source = isCrypto ? "LIVE"
                                : "REGULAR".equalsIgnoreCase(marketState) ? "LIVE"
                                : ("PRE".equalsIgnoreCase(marketState) || "POST".equalsIgnoreCase(marketState)) ? "EXTENDED"
                                : "CLOSED";
                            return Map.of(
                                "symbol", sym,
                                "price", price,
                                "marketState", marketState,
                                "marketTime", marketTime,
                                "source", source
                            );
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
            cleaned = cleaned.substring(start, end + 1);
        }
        // Tolerant fix for common LLM typos: _wave2VerificationNote: -> "wave2VerificationNote":
        cleaned = cleaned.replaceAll("([,{]\\s*)_?([a-zA-Z][a-zA-Z0-9_]*)\\s*:", "$1\"$2\":");
        return cleaned;
    }
}