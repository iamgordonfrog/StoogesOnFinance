package com.stooges.board;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.io.IOException;
import java.io.InputStream;

@Controller
public class PortfolioController {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @GetMapping("/portfolio")
    public String portfolioPage() {
        return "forward:/portfolio.html";
    }

    @GetMapping(value = "/api/portfolio", produces = MediaType.APPLICATION_JSON_VALUE)
    @ResponseBody
    public JsonNode portfolioData() throws IOException {
        try (InputStream is = new ClassPathResource("portfolio.json").getInputStream()) {
            return objectMapper.readTree(is);
        }
    }
}