package com.stooges.board;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(BoardProperties.class)
public class LiveBoardApplication {
    public static void main(String[] args) {
        SpringApplication.run(LiveBoardApplication.class, args);
    }
}
