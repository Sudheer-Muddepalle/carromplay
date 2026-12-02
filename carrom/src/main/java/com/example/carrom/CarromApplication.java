package com.example.carrom;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CarromApplication {
    public static void main(String[] args) {
        SpringApplication.run(CarromApplication.class, args);
    }
}
