package com.nalet.katalog.odownloader;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Connection settings for the in-cluster oDownloader daemon.
 *
 *   odownloader.url      — base URL, e.g. http://odownloader.cloud-nalet-odownloader.svc.cluster.local:8686
 *                          (deliberately the in-cluster Service hostname so we
 *                          bypass the public route + oauth2-proxy; the daemon
 *                          accepts a static bearer token on its direct port).
 *   odownloader.token    — static API token from the daemon's odownloader-api
 *                          secret, mirrored into katalog-beta by the deploy
 *                          pipeline. Blank → integration is disabled.
 *   odownloader.poll-interval-seconds — how often the ingestion service polls
 *                          for FINISHED downloads to import. 15 s gives a
 *                          good responsiveness/load trade-off for the
 *                          typical 30 s–2 min trailer download.
 *
 * When `token` is blank the bean is wired but every public method on
 * {@link OdownloaderClient} short-circuits — useful in dev and when the
 * pipeline hasn't propagated the secret yet (so the app starts cleanly).
 */
@ConfigurationProperties("odownloader")
public class OdownloaderProperties {

    private String url = "";
    private String token = "";
    private long pollIntervalSeconds = 15L;
    /** How long to keep polling a download before giving up. Default 1 h
     *  comfortably covers a feature-length trailer at the slowest of
     *  YouTube-CDN paths; long downloads (full movies) should be queued
     *  via a different surface — this integration is trailer-shaped. */
    private long timeoutMinutes = 60L;

    public boolean isEnabled() {
        return !url.isBlank() && !token.isBlank();
    }

    public String getUrl()               { return url; }
    public void setUrl(String url)       { this.url = url == null ? "" : url; }
    public String getToken()             { return token; }
    public void setToken(String token)   { this.token = token == null ? "" : token; }
    public long getPollIntervalSeconds() { return pollIntervalSeconds; }
    public void setPollIntervalSeconds(long v) { this.pollIntervalSeconds = v; }
    public long getTimeoutMinutes()      { return timeoutMinutes; }
    public void setTimeoutMinutes(long v) { this.timeoutMinutes = v; }
}
