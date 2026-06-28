package com.nalet.katalog.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Verifies the HMAC-SHA256 stream tokens minted by chino-api's
 * auth.Signer (chino-api/internal/auth/stream.go). Both services must
 * be configured with the same {@code STREAM_SIGNING_KEY} (base64) for
 * tokens to validate here.
 *
 * <p>Token format (URL-safe; opaque to clients):
 * {@code base64url(userID|expUnix) "." base64url(HMAC-SHA256(payload, key))}
 *
 * <p>When no key is configured, every {@link #verify} call returns
 * {@code null} — the security filter then falls through to the standard
 * bearer-JWT check. This keeps the service runnable in dev / test
 * environments without the secret.
 */
@Component
public class StreamTokenSigner {

  private static final Logger log = LoggerFactory.getLogger(StreamTokenSigner.class);

  private final byte[] key;

  public StreamTokenSigner(@Value("${stream.signing-key:}") String keyB64) {
    if (keyB64 == null || keyB64.isBlank()) {
      this.key = null;
      log.warn("STREAM_SIGNING_KEY unset; stream-token verification disabled "
          + "(/api/artwork still works with a bearer token)");
      return;
    }
    byte[] decoded;
    try {
      decoded = Base64.getDecoder().decode(keyB64.trim());
    } catch (IllegalArgumentException ex) {
      throw new IllegalStateException("STREAM_SIGNING_KEY must be base64", ex);
    }
    if (decoded.length < 16) {
      throw new IllegalStateException("STREAM_SIGNING_KEY must be at least 16 bytes (base64-decoded)");
    }
    this.key = decoded;
  }

  public boolean isConfigured() {
    return key != null;
  }

  /**
   * Returns the userID embedded in the token if the signature is valid
   * and the token hasn't expired, otherwise {@code null}. Never throws
   * for a malformed/expired token — callers fall through to alternate
   * auth in that case.
   */
  public String verify(String token) {
    if (key == null || token == null || token.isEmpty()) return null;
    int dot = token.indexOf('.');
    if (dot < 1 || dot == token.length() - 1) return null;
    String payload = token.substring(0, dot);
    String sig = token.substring(dot + 1);

    byte[] expected;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      expected = mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII));
    } catch (GeneralSecurityException ex) {
      // HmacSHA256 is always available; init only fails on a zero-length
      // key which the constructor already rejected.
      throw new IllegalStateException("HmacSHA256 unavailable", ex);
    }
    byte[] got;
    byte[] body;
    try {
      got = Base64.getUrlDecoder().decode(sig);
      body = Base64.getUrlDecoder().decode(payload);
    } catch (IllegalArgumentException ex) {
      return null;
    }
    if (!MessageDigest.isEqual(expected, got)) return null;

    String decoded = new String(body, StandardCharsets.UTF_8);
    int pipe = decoded.indexOf('|');
    if (pipe < 1) return null;
    String userID = decoded.substring(0, pipe);
    long expUnix;
    try {
      expUnix = Long.parseLong(decoded.substring(pipe + 1));
    } catch (NumberFormatException ex) {
      return null;
    }
    if (Instant.now().getEpochSecond() > expUnix) return null;
    return Objects.requireNonNullElse(userID, "");
  }
}
