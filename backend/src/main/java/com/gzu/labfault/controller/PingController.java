package com.gzu.labfault.controller;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 连通性探测接口。
 * 前端启动后调用 /api/ping，用于确认前后端已经打通。
 */
@RestController
@RequestMapping("/api")
public class PingController {

    @Value("${spring.application.name:lab-fault-backend}")
    private String appName;

    @GetMapping("/ping")
    public PingResponse ping() {
        return new PingResponse(
                "ok",
                appName,
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        );
    }

    public record PingResponse(String status, String service, String time) {
    }
}
