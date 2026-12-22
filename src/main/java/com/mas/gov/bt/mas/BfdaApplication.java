package com.mas.gov.bt.mas;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableAsync
public class BfdaApplication {

    public static void main(String[] args) {

        // Bhutan time (UTC+6, no DST) for every LocalDateTime.now(); the pod runs in UTC.
        // Asia/Dhaka = same clock, and unlike Asia/Thimphu every Postgres tzdata accepts it.
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Dhaka"));
        SpringApplication.run(BfdaApplication.class, args);
    }

}
