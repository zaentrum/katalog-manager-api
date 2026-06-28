package com.nalet.katalog.security;

import java.io.IOException;
import java.util.List;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Accepts a {@code ?stream=<signed-token>} query parameter as an
 * alternative to a bearer JWT, but only for {@code /api/artwork/**}
 * paths. chino-api's stream tokens (minted via
 * auth.Signer in chino-api/internal/auth/stream.go) survive OIDC silent
 * renews so {@code <img src>} URLs stay stable across renewals — which
 * is the whole point of putting them on artwork.
 *
 * <p>When the token validates, the filter sets a Spring
 * {@code Authentication} carrying the embedded userID and the
 * {@code ROLE_STREAM} authority. {@link SecurityConfig} pairs that with
 * an explicit permitAll on the artwork paths, so the standard
 * resource-server JWT filter is never reached for artwork.
 *
 * <p>Falls through cleanly when no token is present, when the token is
 * malformed/expired, or when {@code STREAM_SIGNING_KEY} is unset —
 * letting the next filter (typically the OAuth2 resource-server filter)
 * try a bearer JWT.
 */
public class StreamTokenAuthFilter extends OncePerRequestFilter {

  private final StreamTokenSigner signer;

  public StreamTokenAuthFilter(StreamTokenSigner signer) {
    this.signer = signer;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/artwork/");
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String token = request.getParameter("stream");
    if (token != null && signer.isConfigured()) {
      String userId = signer.verify(token);
      if (userId != null) {
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
            userId, null, List.of(new SimpleGrantedAuthority("ROLE_STREAM")));
        SecurityContextHolder.getContext().setAuthentication(auth);
      }
    }
    chain.doFilter(request, response);
  }
}
