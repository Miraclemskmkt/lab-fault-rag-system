package com.gzu.labfault;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 基于 RAG 的高校实验室设备故障诊断与工单系统 —— 后端启动类。
 */
@SpringBootApplication
public class LabFaultApplication {

    public static void main(String[] args) {
        SpringApplication.run(LabFaultApplication.class, args);
    }
}
