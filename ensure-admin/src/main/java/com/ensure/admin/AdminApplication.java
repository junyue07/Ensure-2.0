package com.ensure.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class AdminApplication {

    /** 启动独立的管理端，端口等参数由 Spring Boot 从命令行读取。 */
    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }
}
