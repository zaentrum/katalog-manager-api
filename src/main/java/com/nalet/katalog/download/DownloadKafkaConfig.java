package com.nalet.katalog.download;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Kafka consumer wiring for the download-event projection — built in Java,
 * not application.yaml, on purpose.
 *
 * Spring Boot resolves an SSL bundle (spring.ssl.bundle.pem) eagerly during
 * context startup. Pointing such a bundle at a cert that isn't mounted yet
 * crashes the ENTIRE catalog service (observed: CrashLoopBackOff,
 * FileNotFoundException on /etc/kafka-cert/user.crt). The download read model
 * is an optional feature and must never be able to do that.
 *
 * So: this whole config is @ConditionalOnProperty(events-enabled=true), and
 * even then, if the cert files are missing we log loudly and set
 * autoStartup=false on the container factory — the listener simply never
 * starts, the app stays healthy. Nothing Kafka-related is touched when the
 * feature is off (the default).
 *
 * mTLS uses Kafka's native PEM support (ssl.*.type=PEM with inline PEM), so
 * there's no JKS conversion and no Spring SSL bundle involved.
 */
@Configuration
@ConditionalOnProperty(prefix = "download-gateway", name = "events-enabled", havingValue = "true")
public class DownloadKafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(DownloadKafkaConfig.class);

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> downloadKafkaListenerContainerFactory(
            Environment env) {
        String brokers = env.getProperty("download-gateway.kafka.brokers", "");
        String groupId = env.getProperty("download-gateway.kafka.group-id", "stube-katalog-manager");
        String certPath = env.getProperty("download-gateway.kafka.tls-cert", "/etc/kafka-cert/user.crt");
        String keyPath = env.getProperty("download-gateway.kafka.tls-key", "/etc/kafka-cert/user.key");
        String caPath = env.getProperty("download-gateway.kafka.tls-ca", "/etc/kafka-cert/ca.crt");

        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");

        boolean tlsReady = applyTls(props, certPath, keyPath, caPath);

        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props));
        if (!tlsReady) {
            // Enabled but the cert isn't mounted — stay up, just inactive.
            factory.setAutoStartup(false);
            log.error("download-gateway.events-enabled=true but Kafka client certs are missing "
                    + "({}, {}, {}). The download-event consumer will NOT start; the catalog "
                    + "service stays healthy. Mount the stube-katalog-manager cert and restart.",
                    certPath, keyPath, caPath);
        } else {
            log.info("download-event consumer mTLS configured (brokers={}, group={})", brokers, groupId);
        }
        return factory;
    }

    /** Read the PEM files and set Kafka's native PEM SSL props. False if any is missing/unreadable. */
    private static boolean applyTls(Map<String, Object> props, String certPath, String keyPath, String caPath) {
        try {
            Path cert = Path.of(certPath), key = Path.of(keyPath), ca = Path.of(caPath);
            if (!Files.isReadable(cert) || !Files.isReadable(key) || !Files.isReadable(ca)) {
                return false;
            }
            props.put("security.protocol", "SSL");
            props.put("ssl.keystore.type", "PEM");
            props.put("ssl.keystore.certificate.chain", Files.readString(cert));
            props.put("ssl.keystore.key", Files.readString(key));
            props.put("ssl.truststore.type", "PEM");
            props.put("ssl.truststore.certificates", Files.readString(ca));
            return true;
        } catch (Exception e) {
            log.error("failed to read Kafka client certs: {}", e.getMessage());
            return false;
        }
    }
}
