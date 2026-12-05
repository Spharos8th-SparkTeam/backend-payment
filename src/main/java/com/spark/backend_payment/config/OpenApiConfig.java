package com.spark.backend_payment.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

	public static final String BEARER_SCHEME = "bearerAuth";

	@Bean
	public OpenAPI openAPI() {
		SecurityScheme bearerScheme = new SecurityScheme()
				.type(SecurityScheme.Type.HTTP)
				.scheme("bearer")
				.bearerFormat("JWT")
				.description("로그인 응답의 accessToken만 입력합니다. Bearer 접두사는 붙이지 않습니다.");

		return new OpenAPI()
				.info(new Info()
						.title("ReSpark Payment API")
						.version("v1")
						.description("ReSpark 결제 서비스 API 문서입니다."))
				.servers(List.of(
						new Server()
								.url("/")
								.description("ReSpark Payment API Gateway")))
				.addSecurityItem(new SecurityRequirement()
						.addList(BEARER_SCHEME))
				.components(new Components()
						.addSecuritySchemes(BEARER_SCHEME, bearerScheme));
	}
}
