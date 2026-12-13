package com.example.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.data.neo4j.Neo4jDataAutoConfiguration;
import org.springframework.boot.autoconfigure.data.neo4j.Neo4jReactiveDataAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.example.backend.config.BusinessTimeZoneConfig;

import java.util.TimeZone;

@SpringBootApplication(exclude = {
    Neo4jDataAutoConfiguration.class,
    Neo4jReactiveDataAutoConfiguration.class
})
@EnableScheduling  // 启用定时任务
public class BackendApplication {
    public static void main(String[] args) {
        // 时区必须在任何 Spring Bean 加载之前设好：定时任务注册、日志时间戳、
        // 以及任何静态初始化里的 LocalDateTime.now() 都取这一份默认值。
        // 真正的说明与"为什么不用 compose 的 TZ"见 BusinessTimeZoneConfig。
        TimeZone.setDefault(TimeZone.getTimeZone(BusinessTimeZoneConfig.BUSINESS_ZONE));
        SpringApplication.run(BackendApplication.class, args);
    }
}
