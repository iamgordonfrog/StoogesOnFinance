package com.stooges.board;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "stooges")
public class BoardProperties {

    private boolean strictUniverseOnly = true;
    private List<String> universe = List.of("MU");
    private List<String> agentUrls = List.of(
        "http://localhost:8081",
        "http://localhost:8082",
        "http://localhost:8083"
    );
    private Budget budget = new Budget();

    public boolean isStrictUniverseOnly() {
        return strictUniverseOnly;
    }

    public void setStrictUniverseOnly(boolean strictUniverseOnly) {
        this.strictUniverseOnly = strictUniverseOnly;
    }

    public List<String> getUniverse() {
        return universe;
    }

    public void setUniverse(List<String> universe) {
        this.universe = universe;
    }

    public List<String> getAgentUrls() {
        return agentUrls;
    }

    public void setAgentUrls(List<String> agentUrls) {
        this.agentUrls = agentUrls;
    }

    public Budget getBudget() {
        return budget;
    }

    public void setBudget(Budget budget) {
        this.budget = budget;
    }

    public static class Budget {
        private BigDecimal startingBudget = new BigDecimal("50.00");
        private BigDecimal estimatedCostPerRun = new BigDecimal("0.05");

        public BigDecimal getStartingBudget() {
            return startingBudget;
        }

        public void setStartingBudget(BigDecimal startingBudget) {
            this.startingBudget = startingBudget;
        }

        public BigDecimal getEstimatedCostPerRun() {
            return estimatedCostPerRun;
        }

        public void setEstimatedCostPerRun(BigDecimal estimatedCostPerRun) {
            this.estimatedCostPerRun = estimatedCostPerRun;
        }
    }
}