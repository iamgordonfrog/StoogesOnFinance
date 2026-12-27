package com.stooges.fundamentals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.*;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final String AGENT_ID = "agent-fundamentals";
    private static final String DISPLAY_NAME = "Agent_Fundamentals";
    private static final String PERSONA = "Earnings / Margins / Buybacks";

    @Value("${gemini.api-key}")
    private String apiKey;

    @Value("${gemini.model:gemini-3.5-flash-lite}")
    private String model;

    @Value("${gemini.base-url:https://generativelanguage.googleapis.com/v1beta}")
    private String baseUrl;

    private final RestClient restClient = RestClient.create();
    private final ObjectMapper mapper = new ObjectMapper();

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
            Use Google Search to check the latest live facts on %s (Dec 2026).
            Ticker: %s | Tab: %s | Live Anchor Price: $%s
            Search Focus: %s
            Give a concise 2-sentence initial thesis, ONE Search Wave 2 query,
            and ONE sharp direct question to challenge the other agents.
            Respond STRICT JSON only:
            {"round1Message": "...", "wave2SuggestedQuery": "...", "questionToCouncil": "..."}
            """.formatted(DISPLAY_NAME, PERSONA, ticker, ticker, tab, price, wave1Query);

        String raw = callGeminiWithSearch(prompt);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "round1Message", node.path("round1Message").asText(raw),
                "wave2SuggestedQuery", node.path("wave2SuggestedQuery").asText(ticker + " latest news Dec 2026"),
                "questionToCouncil", node.path("questionToCouncil").asText("")
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "round1Message", raw,
                "wave2SuggestedQuery", ticker + " latest news Dec 2026",
                "questionToCouncil", ""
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
            Answer directly in 1-2 tight sentences using live facts if needed.
            Respond STRICT JSON only:
            {"answer": "..."}
            """.formatted(DISPLAY_NAME, PERSONA, ticker, tab, anchor, myRound1, questionFrom, questionText);

        String raw = callGeminiWithSearch(prompt);
        try {
            JsonNode node = mapper.readTree(stripFences(raw));
            return Map.of(
                "agentName", DISPLAY_NAME,
                "answer", node.path("answer").asText(raw)
            );
        } catch (Exception e) {
            return Map.of("agentName", DISPLAY_NAME, "answer", raw);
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
            : List.of("1d", "3d", "1wk", "1mo");

        String tfTemplate = String.join(", ", tfs.stream().map(t -> "\"" + t + "\": 0.00").toList());
        String prompt = """
            You are %s (%s) finalizing your forecast for %s from live anchor price $%s.
            Use Google Search to verify these Wave 2 queries: %s
            Tab: %s | Timeframes: %s
            Output STRICT JSON only with EXACTLY ONE numeric price per timeframe (no bull/base/bear ranges):
            {
              "pricesByTimeframe": { %s },
              "rationale": "1-2 sentences anchored on $%s.",
              "wave2VerificationNote": "1 sentence on what Google Search verified."
            }
            """.formatted(DISPLAY_NAME, PERSONA, ticker, anchor, wave2, tab, tfs, tfTemplate, anchor);

        String raw = callGeminiWithSearch(prompt);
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
                "wave2VerificationNote", root.path("wave2VerificationNote").asText("")
            );
        } catch (Exception e) {
            return Map.of(
                "agentId", AGENT_ID,
                "agentName", DISPLAY_NAME,
                "pricesByTimeframe", Map.of(),
                "rationale", "JSON parse error: " + e.getMessage(),
                "wave2VerificationNote", raw
            );
        }
    }

    private String callGeminiWithSearch(String prompt) {
        String uri = baseUrl + "/models/" + model + ":generateContent?key=" + apiKey;
        Map<String, Object> body = Map.of(
            "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt)))),
            "tools", List.of(Map.of("google_search", Map.of()))
        );
        try {
            String resp = restClient.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
            JsonNode root = mapper.readTree(resp);
            return root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("{}");
        } catch (Exception e) {
            System.err.println("GEMINI ERROR [" + DISPLAY_NAME + "]: " + e.getMessage());
            return "{\"rationale\": \"Gemini API call failed: " + e.getMessage().replace("\"", "'") + "\", \"wave2VerificationNote\": \"ERROR: " + e.getMessage().replace("\"", "'") + "\"}";
        }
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