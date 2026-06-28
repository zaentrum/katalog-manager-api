package com.nalet.katalog.download;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Connection settings for the in-cluster download-gateway.
 *
 *   download-gateway.url            — base URL of the gateway control plane,
 *                                     e.g. http://download-gateway.stube.svc.cluster.local:8080
 *   download-gateway.events-enabled — start the Kafka projection consumer.
 *                                     False in dev / the default profile (no
 *                                     broker), true in the cluster deploy.
 *
 * When {@code url} is blank the command side ({@link DownloadGatewayClient})
 * short-circuits — the Fiori tile still renders the read model, but the
 * New-download / Cancel buttons report the integration as disabled rather
 * than throwing. This keeps the app booting cleanly before the gateway is
 * reachable.
 */
@ConfigurationProperties("download-gateway")
public class DownloadGatewayProperties {

    private String url = "";
    private boolean eventsEnabled = false;

    public boolean isEnabled() {
        return !url.isBlank();
    }

    public String getUrl()                 { return url; }
    public void setUrl(String url)         { this.url = url == null ? "" : url; }
    public boolean isEventsEnabled()       { return eventsEnabled; }
    public void setEventsEnabled(boolean v){ this.eventsEnabled = v; }
}
