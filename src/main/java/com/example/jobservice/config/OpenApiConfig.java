package com.example.jobservice.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    OpenAPI jobServiceOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Job Processing Service")
                .description("Manages background jobs: submission, status tracking, and processing.")
                .version("v1"));
    }
}
