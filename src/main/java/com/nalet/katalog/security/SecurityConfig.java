package com.nalet.katalog.security;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.preauth.AbstractPreAuthenticatedProcessingFilter;

@Configuration
public class SecurityConfig {

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http,
      StreamTokenSigner streamSigner,
      @Value("${auth.disabled:false}") boolean authDisabled) throws Exception {

    http.csrf(csrf -> csrf.disable());
    http.sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS));

    http.authorizeHttpRequests(authz -> {
      // Health endpoints and the static UI bundle are public.
      authz.requestMatchers(
          "/healthz",
          "/actuator/health/**",
          "/katalog/**").permitAll();
      if (authDisabled) {
        authz.anyRequest().permitAll();
      } else {
        // Artwork accepts EITHER a bearer JWT OR a chino-api stream
        // token (validated by StreamTokenAuthFilter below). The path
        // permitAll here lets a stream-token-authenticated request
        // through; bearer-only requests still pass the resource-server
        // JWT validation that runs on the same chain.
        authz.requestMatchers("/api/artwork/**").permitAll();
        // OData and the other custom controllers require a valid JWT.
        authz.anyRequest().authenticated();
      }
    });

    if (!authDisabled) {
      http.oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));
      // Stream-token filter runs ahead of the JWT filter so an
      // already-authenticated request short-circuits to permitAll.
      http.addFilterBefore(new StreamTokenAuthFilter(streamSigner),
          AbstractPreAuthenticatedProcessingFilter.class);
    }

    return http.build();
  }

  /**
   * Custom JwtDecoder kept for future audience binding, but in MVP we only
   * validate issuer (same as alm). The `audience-katalog` Keycloak mapper is
   * still in place on upstream clients so we can flip {@code katalog.audience.required=true}
   * later without a code change.
   */
  @Bean
  JwtDecoder jwtDecoder(
      @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}") String issuer,
      @Value("${katalog.audience:katalog}") String audience,
      @Value("${katalog.audience.required:false}") boolean audienceRequired) {

    NimbusJwtDecoder decoder = NimbusJwtDecoder.withIssuerLocation(issuer).build();
    OAuth2TokenValidator<Jwt> defaultValidators = JwtValidators.createDefaultWithIssuer(issuer);
    if (!audienceRequired) {
      decoder.setJwtValidator(defaultValidators);
      return decoder;
    }
    OAuth2TokenValidator<Jwt> audienceValidator = jwt -> {
      List<String> aud = jwt.getAudience();
      if (aud != null && aud.contains(audience)) {
        return OAuth2TokenValidatorResult.success();
      }
      return OAuth2TokenValidatorResult.failure(
          new org.springframework.security.oauth2.core.OAuth2Error(
              "invalid_audience",
              "required audience '" + audience + "' missing from token aud=" + aud,
              null));
    };
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(defaultValidators, audienceValidator));
    return decoder;
  }
}
