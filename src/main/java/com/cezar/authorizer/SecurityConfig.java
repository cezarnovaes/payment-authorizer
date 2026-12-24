package com.cezar.authorizer;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Configuration
class SecurityConfig {

    @Bean
    SecurityFilterChain api(HttpSecurity http, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        return http
                .csrf(csrf -> csrf.disable()) // bearer tokens only: there is no cookie for a foreign site to ride on
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/**").permitAll() // exists only on the management port
                        .requestMatchers("/v1/accounts/**").hasAuthority("SCOPE_authorizer/accounts")
                        .requestMatchers("/v1/authorizations/**").hasAuthority("SCOPE_authorizer/payments")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(server -> server
                        .jwt(jwt -> { })
                        .authenticationEntryPoint((request, response, e) -> errors.resolveException(request, response, null, e))
                        .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                            @Override
                            public <T extends BearerTokenAuthenticationFilter> T postProcess(T filter) {
                                // By default a failure to fetch the issuer's keys skips the entry point and becomes a bare 500
                                filter.setAuthenticationFailureHandler((request, response, e) -> errors.resolveException(request, response, null, e));
                                return filter;
                            }
                        }))
                .exceptionHandling(handling -> handling
                        .accessDeniedHandler((request, response, e) -> errors.resolveException(request, response, null, e)))
                .build();
    }

    /** Added by Spring Boot to its own checks of signature, issuer and dates, which let a token without an expiry pass. */
    @Bean
    OAuth2TokenValidator<Jwt> requiredClaims() {
        return token -> token.getExpiresAt() != null && token.getClaim("client_id") instanceof String client && !client.isBlank()
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "client_id and exp are required", null));
    }
}
