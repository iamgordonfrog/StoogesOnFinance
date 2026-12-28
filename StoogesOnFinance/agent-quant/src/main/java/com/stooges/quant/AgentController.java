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

    // 2x Decision Desk configuration (decision calls use this lens, NOT the council persona with its bear-case mandate)
    private static final String DECISION_LENS = "Price action and volatility as provided in the fact sheet: 1d/5d/20d moves, realized vs model vol, options put/call, DVOL. You are neutral on this desk (no built-in bear bias); the noise ladder is symmetric and never directional.";
    private static final List<String> R1_FACT_PREFIXES = List.of("F1_", "F2_", "F3_", "F4_", "F5_", "F6_", "F9_", "F11_");
    private static final String OPPOSING_TASK = "the red-team case described in RED TEAM DUTY (max 60 words).";
    private static final String RED_TEAM_BLOCK = "RED TEAM DUTY (you are the designated red team): build the strongest evidence-based case AGAINST the LONG/SHORT stance held by the higher-confidence of Agent_Macro and Agent_Fundamentals (if both are FLAT, argue the best case for taking a directional trade). Cite fact IDs. Put this case in \"strongestOpposing\" and rate how damaging it is in \"counterStrength\" (0-100). Then give YOUR OWN honest final stance: you may agree with the voters if the counter is weak, but you must still write the case. Never answer \"None\".";
    private static final String COUNTER_FIELD = ", \"counterStrength\": 50";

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
            If the Role Directive contains a LIVE DERIVATIVES FACT SHEET, treat its numbers as authoritative for funding, open interest, put/call, DVOL and Fear & Greed, quote them with their venue label, and do not search for them. If it contains a LIVE PRICE FACT SHEET, quote returns and moving averages only from it and never state different ones. Put/call below 1 means call-heavy, not defensive hedging.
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
        // Optional intraday session forecast (Tactical only): the board lists which of open / midday / close are still ahead
        List<String> sessionSlots = new ArrayList<>();
        if (req.get("sessionSlots") instanceof List<?> sl) {
            for (Object o : sl) {
                String k = String.valueOf(o).trim().toLowerCase();
                if (k.equals("open") || k.equals("midday") || k.equals("close")) sessionSlots.add(k);
            }
        }
        String sessionNote = String.valueOf(req.getOrDefault("sessionNote", "")).trim();
        String sessionRule = sessionSlots.isEmpty() ? "" :
            "5. SESSION PRICES: " + sessionNote + " Put ONE number per listed key in \"sessionPrices\" (" + String.join(", ", sessionSlots)
            + "). They are scored later against the real traded price at that moment, so give your honest best estimate, not the anchor by default and not a copy of another agent. Intraday moves are small; keep them consistent with your 1d forecast.";
        String sessionTemplate = sessionSlots.isEmpty() ? "" :
            ",\n  \"sessionPrices\": { " + String.join(", ", sessionSlots.stream().map(k -> "\"" + k + "\": 0.00").toList()) + " }";

        List<String> tfs = tab.equals("LONG_TERM")
            ? List.of("6mo", "1yr", "1.5yr", "2yr")
            : List.of("1d", "7d", "30d");
        // The board may ask for its own list of horizons; other callers keep the defaults above
        if (req.get("horizons") instanceof List<?> hl) {
            List<String> custom = new ArrayList<>();
            for (Object o : hl) {
                String t = String.valueOf(o).trim();
                if (List.of("1d", "7d", "30d", "6mo", "1yr", "1.5yr", "2yr").contains(t) && !custom.contains(t)) custom.add(t);
            }
            if (!custom.isEmpty()) tfs = custom;
        }

        String tfTemplate = String.join(", ", tfs.stream().map(t -> "\"" + t + "\": 0.00").toList());
        String tfDirTemplate = String.join(", ", tfs.stream().map(t -> "\"" + t + "\": \"UP|DOWN|FLAT\"").toList());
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
            4. In "directionCall", commit FIRST to a one-word base-case direction per timeframe relative to the anchor price (UP, DOWN or FLAT). Your numeric price MUST agree with it: UP means above the anchor, DOWN means below the anchor. If the Role Directive contains a LIVE DERIVATIVES FACT SHEET, quote funding, open interest, put/call, DVOL and Fear & Greed ONLY from it, with its venue label, and do not search for them; where it says UNAVAILABLE write "no data". If it contains a LIVE PRICE FACT SHEET, quote returns and moving averages ONLY from it. Put/call below 1 means call-heavy, not defensive hedging.
            %s
            Output STRICT JSON only with EXACTLY ONE numeric base price per timeframe:
            {
              "directionCall": { %s },
              "pricesByTimeframe": { %s },
              "rationale": "1-2 sentences anchored on $%s with Bear/Base/Bull range + invalidation trigger.",
              "wave2VerificationNote": "1 sentence on verified facts & marketState."%s
            }
            """.formatted(
                DISPLAY_NAME, PERSONA, ticker, anchor, wave2, tab, tfs,
                roleDirective.isEmpty() ? "" : "Role Directive: " + roleDirective,
                ethScenarioPrompt.isEmpty() ? "" : "Scenario Focus: " + ethScenarioPrompt,
                anchor,
                sessionRule,
                tfDirTemplate, tfTemplate, anchor, sessionTemplate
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
            JsonNode spNode = root.path("sessionPrices");
            for (String k : sessionSlots) {
                if (spNode.has(k) && spNode.get(k).isNumber()) prices.put(k, spNode.get(k).decimalValue());
            }
            Map<String, String> calls = new LinkedHashMap<>();
            JsonNode dcNode = root.path("directionCall");
            for (String tf : tfs) {
                if (dcNode.has(tf)) {
                    calls.put(tf, dcNode.get(tf).asText("").trim().toUpperCase());
                }
            }
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "pricesByTimeframe", prices,
                "directionCall", calls,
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


    // ------------------------------------------------------------------ 2x Decision Desk (position-blind, no tools, JSON mode)

    @PostMapping("/decide-r1")
    public Map<String, Object> decideRound1(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Map<String, Object> mySheet = sliceFacts(req.get("factSheet"), R1_FACT_PREFIXES);

        String prompt = """
            You are %s on the Stooges 2x Decision Desk. Your lens: %s
            Question: over the hold window "%s", will the underlying %s end HIGHER (LONG), LOWER (SHORT), or is there NO CLEAR EDGE (FLAT)?
            You do not know anyone's position or stop. Judge only the direction of the underlying.

            FROZEN FACT SHEET (code-built, your slice; the ONLY allowed source of facts):
            %s

            RULES:
            1. Every bullet must cite a fact ID (F2, F9, ...) and use only numbers that appear in the fact sheet. If a fact says UNAVAILABLE, write "no data" and never estimate it. Do not search the web.
            2. The noise ladder, model vol, touch probabilities and decay are SYMMETRIC risk measures. They say nothing about direction. Never use them as evidence for LONG or SHORT.
            3. 2x daily-reset decay hurts BOTH long and inverse ETFs. Fidelity cannot fire stops overnight; orders gap at the 9:30 AM ET open.
            4. Catalysts more than 7 days away are irrelevant to this window unless a fact shows a mechanism that acts inside it. Judge every catalyst by size: a dividend under 0.1 percent of the price, or any event with no stated price impact, is immaterial. Read F9 howToReadPutCall literally: put/call below 1 is call-heavy, not defensive.
            5. Over about 2 days a volatile underlying is mostly noise. Choose LONG or SHORT only if at least two of your bullets point the same way with specific facts; otherwise answer FLAT.
            6. Confidence is your probability (0-100) that the underlying ends the window on the side you named. 50 = coin flip, 60 = weak edge, 70 = strong edge, above 75 is almost never justified. For FLAT, give your confidence that there is no tradable edge.
            Respond with STRICT JSON only:
            {"stance": "LONG|SHORT|FLAT", "confidence": 55, "bullets": ["F? ...", "F? ...", "F? ..."], "invalidation": "one measurable condition inside the window"}
            """.formatted(DISPLAY_NAME, DECISION_LENS, holdWindow, ticker, toJson(mySheet));

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiPlain(prompt, usage, 0.5);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agentId", AGENT_ID);
        out.put("agentName", DISPLAY_NAME);
        out.put("usage", usage.toMap());
        try {
            JsonNode n = parseDecisionJson(raw);
            String stance = n.path("stance").asText("").trim().toUpperCase();
            boolean ok = List.of("LONG", "SHORT", "FLAT").contains(stance) && n.has("confidence");
            int conf = Math.max(0, Math.min(100, n.path("confidence").asInt(0)));
            List<String> bullets = new ArrayList<>();
            if (n.path("bullets").isArray()) {
                n.path("bullets").forEach(b -> bullets.add(b.asText("")));
            }
            out.put("stance", ok ? stance : "FLAT");
            out.put("confidence", ok ? conf : 0);
            out.put("bullets", bullets);
            out.put("invalidation", n.path("invalidation").asText(""));
            out.put("valid", ok && !bullets.isEmpty());
        } catch (Exception e) {
            out.put("stance", "FLAT");
            out.put("confidence", 0);
            out.put("bullets", List.of("Parse failure: " + abbreviate(raw)));
            out.put("invalidation", "");
            out.put("valid", false);
        }
        return out;
    }

    @PostMapping("/decide-r2")
    public Map<String, Object> decideRound2(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Object factSheet = req.getOrDefault("factSheet", Map.of());
        Object allR1 = req.getOrDefault("round1", List.of());

        String ownStance = "FLAT";
        int ownConf = 0;
        if (allR1 instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && DISPLAY_NAME.equals(String.valueOf(m.get("agentName")))) {
                    ownStance = String.valueOf(m.get("stance"));
                    ownConf = toInt(m.get("confidence"), 0);
                }
            }
        }

        String prompt = """
            You are %s. Your lens: %s
            Round 2 (debate) on the underlying %s for the hold window "%s".
            FROZEN FACT SHEET (full, code-built):
            %s
            ROUND 1 ENTRIES FROM ALL AGENTS (JSON):
            %s
            YOUR OWN ROUND 1: stance %s, confidence %d.

            Task:
            1. "strongestOpposing": %s
            2. "rebuttalOrUpdate": at most 60 words. Say what you drop or keep and why, citing fact IDs.
            3. Give your final stance and confidence.
            RULES:
            - Agreement among agents is NOT evidence. Change your stance or confidence only because of a specific fact in the sheet that you missed or misread, and name it in "what_changed". Do not hold firm out of habit and do not concede to be polite.
            - Same rules as Round 1: cite fact IDs, use no number outside the sheet, never use risk ladders (noise ladder, touch odds, vol, decay) as directional evidence, and do not search the web.
            %s
            Respond with STRICT JSON only:
            {"strongestOpposing": "...", "rebuttalOrUpdate": "...", "stance_final": "LONG|SHORT|FLAT", "conf_final": 55, "what_changed": "nothing, or the specific fact"%s}
            """.formatted(DISPLAY_NAME, DECISION_LENS, ticker, holdWindow, toJson(factSheet), toJson(allR1),
                ownStance, ownConf, OPPOSING_TASK, RED_TEAM_BLOCK, COUNTER_FIELD);

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiPlain(prompt, usage, 0.3);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agentId", AGENT_ID);
        out.put("agentName", DISPLAY_NAME);
        out.put("usage", usage.toMap());
        out.put("stanceR1", ownStance);
        out.put("confR1", ownConf);
        try {
            JsonNode n = parseDecisionJson(raw);
            String stance = n.path("stance_final").asText("").trim().toUpperCase();
            boolean ok = List.of("LONG", "SHORT", "FLAT").contains(stance) && n.has("conf_final");
            int conf = Math.max(0, Math.min(100, n.path("conf_final").asInt(0)));
            out.put("strongestOpposing", n.path("strongestOpposing").asText(""));
            out.put("rebuttalOrUpdate", n.path("rebuttalOrUpdate").asText(""));
            out.put("stance", ok ? stance : "FLAT");
            out.put("confidence", ok ? conf : 0);
            out.put("whatChanged", n.path("what_changed").asText(""));
            out.put("counterStrength", Math.max(0, Math.min(100, n.path("counterStrength").asInt(0))));
            out.put("valid", ok);
        } catch (Exception e) {
            out.put("strongestOpposing", "");
            out.put("rebuttalOrUpdate", "Parse failure: " + abbreviate(raw));
            out.put("stance", "FLAT");
            out.put("confidence", 0);
            out.put("whatChanged", "");
            out.put("counterStrength", 0);
            out.put("valid", false);
        }
        return out;
    }

    @PostMapping("/judge")
    public Map<String, Object> judgeDecision(@RequestBody Map<String, Object> req) {
        String ticker = String.valueOf(req.getOrDefault("ticker", "ETH-USD"));
        String holdWindow = String.valueOf(req.getOrDefault("holdWindow", "Mon open -> Tue close"));
        Object factSheet = req.getOrDefault("factSheet", Map.of());
        Object r2 = req.getOrDefault("round2", List.of());

        String prompt = """
            You are the impartial Stooges JUDGE for %s over the hold window "%s". You do NOT forecast prices and you do NOT vote.
            FROZEN FACT SHEET:
            %s
            FINAL STANCES AND ARGUMENTS (JSON):
            %s

            Task: state the ONE core crux as a single MEASURABLE statement that, if it is true when the window ends, shows the LONG side was right, and if false shows the SHORT side was right.
            Use only a level or metric that appears in the fact sheet, or "the underlying closes the window above its starting price".
            It must be a statement, not a question, and must contain no number that is not in the fact sheet.
            Respond with STRICT JSON only:
            {"crux": "..."}
            """.formatted(ticker, holdWindow, toJson(factSheet), toJson(r2));

        TokenUsage usage = new TokenUsage();
        String raw = callGeminiPlain(prompt, usage, 0.2);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("usage", usage.toMap());
        try {
            JsonNode n = parseDecisionJson(raw);
            out.put("crux", n.path("crux").asText(""));
        } catch (Exception e) {
            out.put("crux", "");
        }
        return out;
    }

    // ------------------------------------------------------------------ decision helpers

    private String toJson(Object o) {
        try {
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(o);
        } catch (Exception e) {
            return String.valueOf(o);
        }
    }

    private Map<String, Object> sliceFacts(Object sheet, List<String> prefixes) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!(sheet instanceof Map<?, ?> m)) return out;
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            for (String p : prefixes) {
                if (k.startsWith(p)) {
                    out.put(k, e.getValue());
                    break;
                }
            }
        }
        return out;
    }

    private static int toInt(Object o, int dflt) {
        if (o == null) return dflt;
        try {
            return (int) Math.round(Double.parseDouble(String.valueOf(o)));
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 160 ? t.substring(0, 160) + "..." : t;
    }

    /** Parse model JSON without the regex "typo repair" in stripFences (it can corrupt text inside string values). */
    private JsonNode parseDecisionJson(String raw) throws Exception {
        String t = raw == null ? "" : raw.trim();
        t = t.replaceAll("(?s)^```(?:json)?\\s*", "").replaceAll("(?s)\\s*```$", "");
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        if (start >= 0 && end > start) {
            t = t.substring(start, end + 1);
        }
        try {
            return mapper.readTree(t);
        } catch (Exception first) {
            return mapper.readTree(stripFences(raw == null ? "{}" : raw));
        }
    }

    /** Tool-free, JSON-mode Gemini call with retry/backoff. Used by the Decision Desk so every sample sees the same frozen facts. */
    private String callGeminiPlain(String prompt, TokenUsage usage, double temperature) {
        String uri = baseUrl + "/models/" + model + ":generateContent?key=" + apiKey;
        Map<String, Object> body = Map.of(
            "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt)))),
            "generationConfig", Map.of("temperature", temperature, "responseMimeType", "application/json")
        );
        String lastError = "unknown";
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                String resp = restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
                JsonNode root = mapper.readTree(resp);
                usage.add(root.path("usageMetadata"));
                JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
                StringBuilder sb = new StringBuilder();
                if (parts.isArray()) {
                    for (JsonNode part : parts) {
                        if (part.has("text") && !part.path("thought").asBoolean(false)) {
                            sb.append(part.get("text").asText(""));
                        }
                    }
                }
                if (sb.length() > 0) return sb.toString();
                lastError = "empty response";
            } catch (Exception e) {
                lastError = String.valueOf(e.getMessage());
                System.err.println("GEMINI PLAIN ERROR [" + DISPLAY_NAME + "] attempt " + (attempt + 1) + ": " + lastError);
            }
            try {
                Thread.sleep(1000L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return "{\"error\": \"" + lastError.replace("\\", " ").replace("\"", "'") + "\"}";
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