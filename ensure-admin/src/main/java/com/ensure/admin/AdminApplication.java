package com.ensure.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication(exclude=org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
public class AdminApplication {

    /** 启动独立的管理端，端口等参数由 Spring Boot 从命令行读取。 */
    public static void main(String[] args) {
        var app=SpringApplication.run(AdminApplication.class, args);
        String signal=System.getProperty("admin.stopFile");
        if (signal!=null) {
            try (app) {
                while (app.isActive() && !java.nio.file.Files.exists(java.nio.file.Path.of(signal)))
                    java.util.concurrent.TimeUnit.MILLISECONDS.sleep(200);
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }
}
